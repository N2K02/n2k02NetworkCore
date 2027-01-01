#!/usr/bin/env python3
"""Promote the original CI-tested experimental Maven artifacts, not a rebuild."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, Request, build_opener

REPO = "N2K02/n2k02NetworkCore"
GROUP = "dev.n2k02"
MAVEN = f"https://maven.pkg.github.com/{REPO}"
CORE = ".github/workflows/check.yml"
LAN = ".github/workflows/arne-lan.yml"
CORE_JOBS = {"test", "android-socket", "android-library", "native-https",
             "native-tls-lab", "native-smoke (google_apis, 4096)",
             "native-smoke (google_apis_ps16k, 16384)"}
LAN_JOBS = {"lan-aar"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate_input(version, candidate, main):
    require(re.fullmatch(r"(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)", version),
            "version must be a stable numeric Maven version")
    for sha in (candidate, main):
        require(re.fullmatch(r"[a-f0-9]{40}", sha), "full commit SHA required")


def verify_run(run, jobs, candidate, workflow, event):
    require(run.get("head_sha") == candidate, "wrong CI source")
    require(run.get("head_branch") == "experimental", "wrong CI branch")
    require(run.get("path") == workflow and run.get("event") == event, "wrong workflow or trigger")
    require(run.get("status") == "completed" and run.get("conclusion") == "success",
            "CI is not green")
    for key in ("repository", "head_repository"):
        require(run.get(key, {}).get("full_name", "").lower() == REPO.lower(),
                "wrong repository")
    expected = (CORE_JOBS if workflow == CORE else LAN_JOBS).copy()
    if event == "push":
        expected.add("publish-experimental" if workflow == CORE else "publish-lan-experimental")
    names = {job["name"]: job["conclusion"] for job in jobs}
    require(len(names) == len(jobs), "duplicate CI job name")
    require(expected <= names.keys(), "missing required CI jobs")
    require(all(names[name] == "success" for name in expected), "required CI job failed")


def api(path):
    return json.loads(subprocess.check_output(["gh", "api", f"repos/{REPO}/{path}"]))


def verify_main(main, candidate):
    ref = api("git/ref/heads/main")
    require(ref["object"]["sha"] == main, "main moved; reapprove exact head")
    require(api(f"commits/{main}")["commit"]["tree"]["sha"] ==
            api(f"commits/{candidate}")["commit"]["tree"]["sha"],
            "main is not the exact tested experimental source tree")


def verify_ci(run_id, candidate, workflow, event):
    require(re.fullmatch(r"[1-9]\d*", run_id), "invalid CI run ID")
    run = api(f"actions/runs/{run_id}")
    jobs = api(f"actions/runs/{run_id}/attempts/{run['run_attempt']}/jobs?per_page=100")
    require(jobs["total_count"] == len(jobs["jobs"]), "incomplete CI job listing")
    verify_run(run, jobs["jobs"], candidate, workflow, event)


def download(run, artifact, dest):
    subprocess.run(["gh", "run", "download", run, "--repo", REPO,
                    "--name", artifact, "--dir", str(dest)], check=True)


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


class PackageRedirect(HTTPRedirectHandler):
    """Allow HTTPS artifact redirects without forwarding repository credentials."""
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        target = urlsplit(newurl)
        require(target.scheme == "https" and not target.username and not target.password,
                "unsafe Maven redirect")
        redirected = super().redirect_request(req, fp, code, msg, headers, newurl)
        if redirected and target.netloc != urlsplit(req.full_url).netloc:
            redirected.remove_header("Authorization")
        return redirected


def remote(version, name, ext):
    user, token = os.environ["GITHUB_ACTOR"], os.environ["GITHUB_TOKEN"]
    credentials = base64.b64encode(f"{user}:{token}".encode()).decode()
    url = f"{MAVEN}/dev/n2k02/{name}/{version}/{name}-{version}.{ext}"
    try:
        with build_opener(PackageRedirect()).open(
                Request(url, headers={"Authorization": f"Basic {credentials}"}), timeout=60) as resp:
            # Hash incrementally; do not retain package contents.
            h = hashlib.sha256()
            while chunk := resp.read(65536):
                h.update(chunk)
            return h.hexdigest()
    except HTTPError as e:
        if e.code == 404:
            return None
        raise RuntimeError(f"Maven readback failed: HTTP {e.code}") from None


def deployment_plan(artifact_hash, expected_exp, existing):
    require(artifact_hash == expected_exp, "CI artifact differs from published experimental package")
    require(existing in (None, artifact_hash), "stable coordinate already contains different bytes")
    return existing is None


def promote(args):
    validate_input(args.version, args.candidate, args.main)
    require(os.environ.get("GITHUB_REF") == "refs/heads/main", "stable publishing requires main")
    require(os.environ.get("GITHUB_SHA") == args.main, "workflow revision mismatch")
    require(os.environ.get("GITHUB_EVENT_NAME") == "workflow_dispatch", "manual promotion only")
    require(os.environ.get("DEVICE_VALIDATED") == "true", "device validation confirmation required")
    verify_main(args.main, args.candidate)
    for run, workflow, event in (
        (args.core_push, CORE, "push"), (args.lan_push, LAN, "push"),
        (args.core_pr, CORE, "pull_request"), (args.lan_pr, LAN, "pull_request"),
    ):
        verify_ci(run, args.candidate, workflow, event)
    exp = f"0.1.0-exp-{args.candidate[:12]}"
    with tempfile.TemporaryDirectory() as temp:
        root = Path(temp)
        download(args.core_push, "experimental-networkcore-aar", root / "core")
        download(args.lan_push, "experimental-networkcore-lan-aar", root / "lan")
        core_files = list((root / "core").glob("*.aar"))
        require(len(core_files) == 1, "expected exactly one normal AAR")
        core = core_files[0]
        subprocess.run(["python3", "android/verify-aar.py", str(core)], check=True)
        artifacts = [
            ("networkcore", "aar", core),
            ("networkcore-lan", "aar", root / "lan/networkcore-lan.aar"),
            ("networkcore-lan-host-linux-x86_64", "jar", root / "lan/networkcore-lan-host-linux-x86_64.jar"),
        ]
        plan = []
        for name, ext, path in artifacts:
            sha = digest(path)
            deploy = deployment_plan(sha, remote(exp, name, ext), remote(args.version, name, ext))
            plan.append((name, ext, path, sha, deploy))
            print(f"Verified {name} {sha}; {'publish' if deploy else 'already identical'}", flush=True)
        verify_main(args.main, args.candidate)
        for name, ext, path, sha, deploy in plan:
            if deploy:
                subprocess.run([
                    "mvn", "--batch-mode",
                    "org.apache.maven.plugins:maven-deploy-plugin:3.1.3:deploy-file",
                    f"-Dfile={path}", f"-DgroupId={GROUP}", f"-DartifactId={name}",
                    f"-Dversion={args.version}", f"-Dpackaging={ext}", "-DgeneratePom=true",
                    "-DrepositoryId=github", f"-Durl={MAVEN}",
                ], check=True)
            require(remote(args.version, name, ext) == sha, "stable Maven readback mismatch")
        print(f"Stable {args.version}: all three artifacts match the exact tested candidate.", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    for field in ("version", "candidate", "main", "core-push", "lan-push", "core-pr", "lan-pr"):
        parser.add_argument("--" + field, required=True)
    promote(parser.parse_args())

import importlib.util
from pathlib import Path
import unittest
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("promote", Path(__file__).with_name("promote-stable.py"))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)
SHA = "a" * 40

def run(workflow=m.CORE, event="push"):
    return dict(path=workflow, event=event, head_sha=SHA, head_branch="experimental",
                status="completed", conclusion="success",
                repository={"full_name": m.REPO}, head_repository={"full_name": m.REPO})

def jobs(workflow=m.CORE, event="push"):
    names = m.CORE_JOBS if workflow == m.CORE else m.LAN_JOBS
    names = names | ({"publish-experimental" if workflow == m.CORE else "publish-lan-experimental"} if event == "push" else set())
    return [dict(name=name, conclusion="success") for name in names]


class PromotionTests(unittest.TestCase):
    def test_valid(self):
        m.validate_input("0.1.0", SHA, SHA)
        for workflow in (m.CORE, m.LAN):
            for event in ("pull_request", "push"):
                m.verify_run(run(workflow, event), jobs(workflow, event), SHA, workflow, event)
    def test_bad_input(self):
        for ver in ("0.1.0-exp", "0.1.0\n", "1.2", "00.1.0", "a/b"):
            with self.assertRaises(ValueError):
                m.validate_input(ver, SHA, SHA)
        for sha in ("a"*12, "f"*41, "x"*40):
            with self.assertRaises(ValueError):
                m.validate_input("0.1.0", sha, SHA)
    def test_bad_run(self):
        for key, value in (("head_sha", "b"*40), ("event", "pull_request"),
                           ("head_branch", "main"), ("path", m.LAN),
                           ("status", "in_progress"), ("conclusion", "failure"),
                           ("repository", {"full_name": "Other/repo"}),
                           ("head_repository", {"full_name": "Other/fork"})):
            meta = run()
            meta[key] = value
            with self.assertRaises(ValueError):
                m.verify_run(meta, jobs(), SHA, m.CORE, "push")
    def test_required_jobs(self):
        for j in jobs():
            missing = [x for x in jobs() if x["name"] != j["name"]]
            with self.assertRaises(ValueError):
                m.verify_run(run(), missing, SHA, m.CORE, "push")
            bad = jobs()
            next(x for x in bad if x["name"] == j["name"])["conclusion"] = "skipped"
            with self.assertRaises(ValueError):
                m.verify_run(run(), bad, SHA, m.CORE, "push")
    def test_main_exact_tree(self):
        main, candidate = "a"*40, "b"*40
        def lookup(path):
            if path == "git/ref/heads/main":
                return {"object":{"sha":main}}
            return {"commit":{"tree":{"sha":"t"}}}
        with patch.object(m, "api", side_effect=lookup):
            m.verify_main(main, candidate)
        with patch.object(m, "api", return_value={"object":{"sha":candidate}}):
            with self.assertRaises(ValueError):
                m.verify_main(main, candidate)
        with patch.object(m, "api", side_effect=[{"object":{"sha":main}}, {"commit":{"tree":{"sha":"t"}}}, {"commit":{"tree":{"sha":"u"}}}]):
            with self.assertRaises(ValueError):
                m.verify_main(main, candidate)
    def test_redirect_credentials(self):
        request = m.Request(m.MAVEN, headers={"Authorization": "test"})
        redirect = m.PackageRedirect()
        cross = redirect.redirect_request(request, None, 302, "", {}, "https://packages.example/file")
        self.assertIsNone(cross.get_header("Authorization"))
        same = redirect.redirect_request(request, None, 302, "", {}, m.MAVEN + "/file")
        self.assertEqual(same.get_header("Authorization"), "test")
        for url in ("http://packages.example/file", "https://user:password@packages.example/file"):
            with self.assertRaises(ValueError):
                redirect.redirect_request(request, None, 302, "", {}, url)
    def test_artifact_readback(self):
        self.assertTrue(m.deployment_plan("a", "a", None))
        self.assertFalse(m.deployment_plan("a", "a", "a"))
        for exp, existing in ((None,None), ("b",None), ("a","b")):
            with self.assertRaises(ValueError):
                m.deployment_plan("a", exp, existing)

if __name__ == "__main__":
    unittest.main()

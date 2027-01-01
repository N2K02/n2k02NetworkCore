#!/usr/bin/env python3
"""Reject accidental inclusion of extended Android classes in updater-only AAR."""
from io import BytesIO
from sys import argv
from zipfile import ZipFile

prefix = "dev/n2k02/networkcore/"
required = {"RustCore", "AndroidVerifiedUpdateTransfer", "VerifiedUpdateRequest",
            "VerifiedUpdateSession", "AdaptiveNetworkSelector", "MobileBudget"}
excluded = {"RangePlanner", "StreamingPlanner", "VerifiedCache", "MeasurementLease",
            "MeasurementNative", "ArnePassiveMeter", "BoostDownloader",
            "NetworkSession", "NativeHttpsSession", "NativeTransferBridge", "LiveRecoveryPolicy"}
with ZipFile(argv[1]) as aar, ZipFile(BytesIO(aar.read("classes.jar"))) as jar:
    classes = {name[len(prefix):-6].split("$", 1)[0] for name in jar.namelist()
               if name.startswith(prefix) and name.endswith(".class")}
    if required - classes or excluded & classes:
        raise ValueError(f"Missing={required - classes}, extended={excluded & classes}")
    print("Verified isolated updater managed surface:", sorted(classes))

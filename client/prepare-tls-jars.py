#!/usr/bin/env python3

import glob
import os
import tempfile
import zipfile


def is_android_incompatible(name):
    normalized = name.upper()
    return (name.startswith("META-INF/versions/")
            or (normalized.startswith("META-INF/")
                and normalized.endswith((".SF", ".RSA", ".DSA")))
            or normalized.startswith("META-INF/SIG-"))


def prepare(path):
    directory = os.path.dirname(path)
    temporary = tempfile.NamedTemporaryFile(
        prefix=".tls-jar-", suffix=".jar", dir=directory, delete=False)
    temporary.close()
    try:
        with zipfile.ZipFile(path, "r") as source:
            with zipfile.ZipFile(temporary.name, "w") as target:
                for entry in source.infolist():
                    if not is_android_incompatible(entry.filename):
                        target.writestr(entry, source.read(entry.filename))
        os.replace(temporary.name, path)
    except Exception:
        if os.path.exists(temporary.name):
            os.remove(temporary.name)
        raise


if __name__ == "__main__":
    jars = sorted(glob.glob(os.path.join(
        os.path.dirname(__file__), "libs", "*-jdk15on-*.jar")))
    if not jars:
        raise SystemExit("No Bouncy Castle jdk15on jars found in client/libs")
    for jar in jars:
        prepare(jar)
        print("Prepared " + os.path.basename(jar) + " for Android dx")

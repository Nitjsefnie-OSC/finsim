#!/usr/bin/env python3
"""Verify the Java images are built from the checkout, not from a JAR left in build/libs."""

import io
import re
import subprocess
import tarfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
MODULES = ("finsim-api", "samples/bank-java", "samples/atm-java")
MIGRATIONS = ("finsim-api", "finsim-registry")
STALE = "0-stale.jar"  # sorts first, as a JAR of an earlier version would


def app_jar(image):
    container = subprocess.run(
        ["docker", "create", image], check=True, stdout=subprocess.PIPE, text=True
    ).stdout.strip()
    try:
        archive = subprocess.run(
            ["docker", "cp", f"{container}:/app/app.jar", "-"], check=True, stdout=subprocess.PIPE
        ).stdout
    finally:
        subprocess.run(["docker", "rm", container], check=True, stdout=subprocess.DEVNULL)
    with tarfile.open(fileobj=io.BytesIO(archive)) as tar:
        return tar.extractfile("app.jar").read()


def migrations_in(jar):
    """The migrations by file name, from the application and from the libraries inside it."""
    found = {}
    for name in jar.namelist():
        if "db/migration/" in name and name.endswith(".sql"):
            found[Path(name).name] = jar.read(name)
        elif re.search(r"BOOT-INF/lib/finsim-.*\.jar$", name):
            with zipfile.ZipFile(io.BytesIO(jar.read(name))) as library:
                found.update(migrations_in(library))
    return found


def check(module):
    image = f"{module.split('/')[-1]}:source-check"
    libs = ROOT / module / "build/libs"
    libs.mkdir(parents=True, exist_ok=True)
    stale = libs / STALE
    # An empty but valid archive: a build that took it would still finish.
    with zipfile.ZipFile(stale, "w") as jar:
        jar.writestr("STALE", "left by an earlier checkout")
    try:
        subprocess.run(
            ["docker", "build", "-f", str(ROOT / module / "Dockerfile"), "-t", image, str(ROOT)],
            check=True,
        )
    finally:
        stale.unlink()

    with zipfile.ZipFile(io.BytesIO(app_jar(image))) as jar:
        assert "STALE" not in jar.namelist(), f"{module}: the image runs the JAR left in build/libs"
        if module == "finsim-api":
            checkout = {
                path.name: path.read_bytes()
                for owner in MIGRATIONS
                for path in (ROOT / owner / "src/main/resources/db/migration").glob("*.sql")
            }
            built = migrations_in(jar)
            assert checkout and built == checkout, (sorted(built), sorted(checkout))
    print(f"{module}: the image is built from the checkout")


def main():
    for module in MODULES:
        check(module)


if __name__ == "__main__":
    main()

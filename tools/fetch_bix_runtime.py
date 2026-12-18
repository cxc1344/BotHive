#!/usr/bin/env python3
"""Build-time only. No package managers or installer scripts run, and never stage arbitrary cache files."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import shutil
import tarfile
import tempfile
import urllib.parse
import urllib.request

LOCK = Path(__file__).with_name("bix-runtime.lock.json")
EXPECTED = {"ca.bhpkg"} | {f"{abi}/{name}.bhpkg" for abi in ("arm64", "amd64") for name in ("ubuntu", "node")}
HOSTS = {"cdimage.ubuntu.com", "nodejs.org", "curl.se"}


def verify(stream, item, output=None):
    checksum = hashlib.sha256()
    n = 0
    while True:
        chunk = stream.read(1024 * 256)
        if not chunk:
            break
        n += len(chunk)
        if n > item["bytes"]:
            raise ValueError("Oversize input: " + item["target"])
        checksum.update(chunk)
        if output is not None:
            output.write(chunk)
    if n != item["bytes"] or checksum.hexdigest() != item["sha256"]:
        raise ValueError("Size or SHA-256 mismatch: " + item["target"])


def source_index(tar):
    """Index all installed source versions, including generated binaries with a different source name."""
    with tarfile.open(tar, "r:gz") as archive:
        db = archive.extractfile("var/lib/dpkg/status").read().decode()
    groups = {}
    for record in db.split("\n\n"):
        package = dict(line.split(": ", 1) for line in record.splitlines() if ": " in line and not line[0].isspace())
        if not package.get("Status", "").endswith(" ok installed"):
            continue
        source = package.get("Source", package["Package"]).split()
        name = source[0]
        version = source[1].strip("()") if len(source) > 1 else package["Version"]
        groups.setdefault((name, version), []).append(package["Package"])
    if len(groups) < 50:
        raise ValueError("Incomplete dpkg source catalogue")
    return [dict(source=name, version=version, binaries=sorted(packages),
                 url="https://launchpad.net/ubuntu/+source/" + name + "/" + version)
            for (name, version), packages in sorted(groups.items())]


def acquire(item, cache, offline):
    addr = urllib.parse.urlsplit(item["url"])
    if addr.scheme != "https" or addr.netloc not in HOSTS:
        raise ValueError("Unknown upstream")
    path = cache / Path(addr.path).name
    if path.is_file():
        with path.open("rb") as src:
            verify(src, item)
        return path
    if offline:
        raise FileNotFoundError(f"Offline build needs {path} from {item['url']}")
    print("Fetching locked input:", path.name, flush=True)
    with tempfile.TemporaryDirectory(dir=cache) as temp:
        tmp = Path(temp) / "download"
        with urllib.request.urlopen(item["url"], timeout=180) as src, tmp.open("wb") as out:
            if urllib.parse.urlsplit(src.url).scheme != "https":
                raise ValueError("Insecure redirect")
            verify(src, item, out)
        os.replace(tmp, path)
    return path


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cache", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--offline", action="store_true")
    args = parser.parse_args()
    args.cache.mkdir(parents=True, exist_ok=True)
    args.out.mkdir(parents=True, exist_ok=True)
    items = json.loads(LOCK.read_text())["inputs"]
    if len(items) != len(EXPECTED) or {p["target"] for p in items} != EXPECTED:
        raise ValueError("The installer requires exactly two base images, two Node archives and one CA bundle")
    dest = args.out / "bix-runtime"
    with tempfile.TemporaryDirectory(dir=args.out) as stage:
        root = Path(stage) / "bix-runtime"
        catalog = {}
        for item in items:
            src = acquire(item, args.cache, args.offline)
            target = root / item["target"]
            target.parent.mkdir(parents=True, exist_ok=True)
            with src.open("rb") as inp, target.open("xb") as out:
                verify(inp, item, out)
            if target.name == "ubuntu.bhpkg":
                catalog[target.parent.name] = source_index(target)
        shutil.copyfile(LOCK, root / "runtime.json")
        project = LOCK.parent.parent
        shutil.copyfile(project / "THIRD_PARTY_NOTICES.md", root / "NOTICE.txt")
        shutil.copyfile(project / "licenses/GPL-2.0.txt", root / "GPL-2.0.txt")
        (root / "ubuntu-sources.json").write_text(json.dumps(catalog, indent=2) + "\n")
        if dest.exists():
            shutil.rmtree(dest)
        os.replace(root, dest)
    print("Offline Ubuntu + Node ready (arm64, amd64); no model CLIs embedded.")


if __name__ == "__main__":
    main()

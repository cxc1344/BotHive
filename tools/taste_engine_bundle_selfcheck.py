#!/usr/bin/env python3
"""Offline validation of all Taste Engine builtin assets; optionally verify their APK copies."""
import argparse
import hashlib
import json
import re
import zipfile
from pathlib import Path

PIN = "325f84e07a248b557e47c46db2dfaf101ee8674e"
SHA = "28ea4e19e75eedade18b37e976910a012f693f2e906d6badc3226e7b9047514d"
SKILL = "840d0090037be1baa54ba1557af4e3dcdf785250470b3c6f8b8abd8eb3a564a4"
ROOT = Path(__file__).resolve().parents[1] / "app/src/main/assets/skills/taste-engine"
parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument("--apk", type=Path)
args = parser.parse_args()
manifest = json.loads((ROOT / "BOTHIVE-ORIGIN.json").read_text())
assert manifest["commit"] == PIN and manifest["release_zip_sha256"] == SHA
assert manifest["version"] == "5.5.0"
assert manifest["members"]["SKILL.md"] == SKILL
assert len(manifest["members"]) == 136
assert {"BOTHIVE-ORIGIN.json", *manifest["members"]} == {
    path.relative_to(ROOT).as_posix() for path in ROOT.rglob("*") if path.is_file()
}
for name, digest in manifest["members"].items():
    assert hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, name
assert re.search(r"^version: 5\.5\.0$", (ROOT / "SKILL.md").read_text(), re.M)
styles = json.loads((ROOT / "data/styles.json").read_text())
assert styles["version"] == "5.5.0" and styles["count"] == len(styles["styles"]) == 29
assert len({row["id"] for row in styles["styles"]}) == 29
for row in styles["styles"]:
    assert row["specimen"] in manifest["members"], row["id"]
loom = next(row for row in styles["styles"] if row["id"] == "loom-selvedge")
assert loom["name"] == "经纬织场"
assert loom["specimen"] + ".taste-proof.json" in manifest["members"]
assert (ROOT / "LICENSE").read_text().startswith("MIT License")
assert (ROOT / "assets/fonts/LICENSE-OFL.txt").is_file()
if args.apk:
    prefix = "assets/skills/taste-engine/"
    with zipfile.ZipFile(args.apk) as apk:
        shipped = {name[len(prefix):] for name in apk.namelist() if name.startswith(prefix) and not name.endswith("/")}
        assert shipped == {"BOTHIVE-ORIGIN.json", *manifest["members"]}
        for name in shipped:
            assert apk.read(prefix + name) == (ROOT / name).read_bytes(), name
print("Taste Engine 5.5.0 · 29 worlds · Loom Selvedge · 137 exact bundled files" + (" · packaged APK verified" if args.apk else ""))

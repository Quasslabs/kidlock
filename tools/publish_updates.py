"""Puts app updates in a folder that KidLock Updates can read: the APK files and updates.json.

usage: python tools/publish_updates.py --aapt2 <path to aapt2> --out <folder> app1.apk app2.apk ...

Copy the folder to the server afterwards, with updates.json last, so a device never sees a list that
names a file that is not there yet. Serve it as plain files. Entries for apps that are not named here are
kept from the updates.json already in the folder.
"""
import argparse
import hashlib
import json
import pathlib
import re
import shutil
import subprocess


def badging(aapt2, apk):
    out = subprocess.run([aapt2, "dump", "badging", str(apk)], capture_output=True, text=True, encoding="utf-8").stdout
    found = re.search(r"^package: name='([\w.]+)' versionCode='(\d+)'", out, re.M)
    if not found:
        raise SystemExit(f"{apk} is not a readable APK")
    return found.group(1), int(found.group(2))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--aapt2", required=True)
    parser.add_argument("--out", required=True, type=pathlib.Path)
    parser.add_argument("apks", nargs="+", type=pathlib.Path)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    listing = args.out / "updates.json"
    apps = {}
    if listing.exists():
        apps = {a["package"]: a for a in json.loads(listing.read_text(encoding="utf-8"))["apps"]}
    for apk in args.apks:
        package, version = badging(args.aapt2, apk)
        if package in apps and version < apps[package]["versionCode"]:
            raise SystemExit(f"{package}: {version} is older than the published {apps[package]['versionCode']}")
        name = f"{package}-{version}.apk"
        shutil.copyfile(apk, args.out / name)
        data = (args.out / name).read_bytes()
        apps[package] = {"package": package, "versionCode": version, "file": name,
                         "sha256": hashlib.sha256(data).hexdigest(), "size": len(data)}
        print(f"{name}  {len(data)} bytes")
    listing.write_text(json.dumps({"apps": sorted(apps.values(), key=lambda a: a["package"])}, indent=1) + "\n",
                       encoding="utf-8", newline="\n")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Pack a fixture directory into a reproducible .ztplugin next to this script.

Usage: python3 pack.py <fixture-dir>...

Entries are sorted (plugin.json first), carry a fixed timestamp and mode 0644, so
packing the same source twice gives the same bytes. Standard library only.
"""

import json
import os
import stat
import sys
import zipfile

FIXED_TIME = (1980, 1, 1, 0, 0, 0)


def pack(source, out_dir):
    with open(os.path.join(source, "plugin.json"), encoding="utf-8") as f:
        manifest = json.load(f)
    files = []
    for dirpath, dirnames, filenames in os.walk(source):
        dirnames.sort()
        for name in sorted(filenames):
            path = os.path.join(dirpath, name)
            files.append((os.path.relpath(path, source).replace(os.sep, "/"), path))
    files.sort(key=lambda item: (item[0] != "plugin.json", item[0]))
    out = os.path.join(out_dir, "%s-%s.ztplugin" % (manifest["id"], manifest["version"]))
    mode = (stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH) << 16
    with zipfile.ZipFile(out, "w") as zf:
        for rel, path in files:
            info = zipfile.ZipInfo(rel, date_time=FIXED_TIME)
            info.compress_type = zipfile.ZIP_DEFLATED
            info.external_attr = mode
            with open(path, "rb") as f:
                zf.writestr(info, f.read())
    return out


def main(argv):
    if len(argv) < 2:
        print("usage: pack.py <fixture-dir>...", file=sys.stderr)
        return 2
    here = os.path.dirname(os.path.abspath(__file__))
    for source in argv[1:]:
        print(pack(source, here))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))

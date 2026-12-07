#!/usr/bin/env python3
"""Build the chroot-ng runtime as an Android native library.

Downloads the source tarball pinned in upstream/chroot-ng.json, verifies its
SHA256, extracts it under build/chroot-ng-src and cross-compiles it with the
Android NDK clang for aarch64 (API 26, matching minSdk). The upstream Makefile
produces a freestanding static executable; like the PRoot loader it is shipped
under a .so name so Android extracts it into the native library directory.

The downloaded tarball is cached in build/chroot-ng-cache (git-ignored), so
repeated runs do not need the network as long as the cache is intact. The NDK
is located through ANDROID_NDK_HOME, ANDROID_NDK_LATEST_HOME or the newest
version under $ANDROID_HOME/ndk; it is never installed automatically.
"""

import hashlib
import json
import os
import posixpath
import re
import shutil
import struct
import subprocess
import sys
import tarfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
REGISTRATION = ROOT / "upstream" / "chroot-ng.json"
CACHE_DIR = ROOT / "build" / "chroot-ng-cache"
TARBALL = CACHE_DIR / "source.tar.gz"
SRC_DIR = ROOT / "build" / "chroot-ng-src"

TARGET = "aarch64-linux-android26"

ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")

PT_INTERP = 3
EM_AARCH64 = 183
ET_NAMES = {0: "ET_NONE", 1: "ET_REL", 2: "ET_EXEC", 3: "ET_DYN", 4: "ET_CORE"}


class BuildError(Exception):
    pass


def fail(message):
    raise BuildError(message)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def load_registration():
    if not REGISTRATION.is_file():
        fail(f"registration file {REGISTRATION} not found")
    try:
        registration = json.loads(REGISTRATION.read_text(encoding="utf-8"))
    except json.JSONDecodeError as error:
        fail(f"{REGISTRATION} is not valid JSON: {error}")
    for field in ("name", "source", "kind", "commit", "tarball_sha256", "outputs"):
        if field not in registration:
            fail(f"{REGISTRATION} lacks required field {field!r}")
    if registration["kind"] != "git-source":
        fail(f"{REGISTRATION} kind {registration['kind']!r} is not supported here")
    if not re.fullmatch(r"[0-9a-f]{64}", registration["tarball_sha256"]):
        fail(f"{REGISTRATION} tarball_sha256 is not a SHA256 hex digest")
    return registration


def tarball_url(source, commit):
    """Derive the GitHub source tarball URL for a pinned commit."""
    match = re.fullmatch(r"https://github\.com/([^/]+)/([^/]+)/?", source)
    if not match:
        fail(f"cannot derive a source tarball URL from {source!r}")
    owner, repo = match.groups()
    repo = repo.removesuffix(".git")
    if not repo:
        fail(f"cannot derive a source tarball URL from {source!r}")
    return f"https://codeload.github.com/{owner}/{repo}/tar.gz/{commit}"


def fetch_tarball(registration):
    """Return the cached tarball path, downloading it first if needed."""
    expected = registration["tarball_sha256"]
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    if TARBALL.is_file() and sha256_file(TARBALL) == expected:
        return TARBALL
    url = tarball_url(registration["source"], registration["commit"])
    part = TARBALL.with_name(TARBALL.name + ".part")
    request = urllib.request.Request(
        url, headers={"User-Agent": "zerotermux-next-build-chroot-ng"}
    )
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            part.write_bytes(response.read())
    except OSError as error:
        part.unlink(missing_ok=True)
        fail(f"download failed for {url}: {error}")
    digest = sha256_file(part)
    if digest != expected:
        part.unlink(missing_ok=True)
        fail(f"SHA256 mismatch for {url}: expected {expected}, got {digest}")
    part.replace(TARBALL)
    return TARBALL


def safe_member_name(name):
    rel = name
    while rel.startswith("./"):
        rel = rel[2:]
    norm = posixpath.normpath(rel)
    if norm.startswith("/") or norm == ".." or norm.startswith("../"):
        fail(f"unsafe path in source archive: {name!r}")
    return norm


def extract_tarball(archive_path):
    """Extract into SRC_DIR and return the directory holding the Makefile."""
    if SRC_DIR.exists():
        try:
            shutil.rmtree(SRC_DIR)
        except OSError as error:
            fail(f"cannot clean {SRC_DIR}: {error}")
    SRC_DIR.mkdir(parents=True)
    with tarfile.open(archive_path, "r:gz") as archive:
        members = archive.getmembers()
        for member in members:
            safe_member_name(member.name)
        for member in members:
            rel = safe_member_name(member.name)
            target = SRC_DIR.joinpath(*rel.split("/"))
            if member.isdir():
                target.mkdir(parents=True, exist_ok=True)
            elif member.isfile():
                target.parent.mkdir(parents=True, exist_ok=True)
                content = archive.extractfile(member)
                if content is None:
                    fail(f"cannot read {member.name!r} from the source archive")
                target.write_bytes(content.read())
            # Symlinks and device nodes are not expected in a GitHub source
            # tarball; anything else is skipped rather than trusted.
    entries = [path for path in SRC_DIR.iterdir()]
    if len(entries) == 1 and entries[0].is_dir():
        return entries[0]
    if (SRC_DIR / "Makefile").is_file():
        return SRC_DIR
    fail("cannot locate the source root inside the extracted archive")


def ndk_version_key(path):
    return [int(part) if part.isdigit() else 0 for part in re.split(r"[.-]", path.name)]


def find_ndk():
    for var in ("ANDROID_NDK_HOME", "ANDROID_NDK_LATEST_HOME"):
        value = os.environ.get(var, "").strip()
        if not value:
            continue
        ndk = Path(value)
        if (ndk / "toolchains" / "llvm" / "prebuilt").is_dir():
            return ndk
        fail(f"{var} points to {value}, which is not an NDK "
             "(missing toolchains/llvm/prebuilt)")
    android_home = os.environ.get("ANDROID_HOME", "").strip()
    if android_home:
        ndk_root = Path(android_home) / "ndk"
        if ndk_root.is_dir():
            candidates = [p for p in ndk_root.iterdir() if p.is_dir()]
            candidates.sort(key=ndk_version_key, reverse=True)
            for candidate in candidates:
                if (candidate / "toolchains" / "llvm" / "prebuilt").is_dir():
                    return candidate
    fail("Android NDK not found: set ANDROID_NDK_HOME or "
         "ANDROID_NDK_LATEST_HOME, or install the NDK under $ANDROID_HOME/ndk/ "
         "(see https://developer.android.com/studio/projects/install-ndk). "
         "This script does not install the NDK.")


def find_clang(ndk):
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt"
    exe = "clang.exe" if os.name == "nt" else "clang"
    hosts = sorted(p for p in prebuilt.iterdir() if (p / "bin" / exe).is_file())
    if not hosts:
        fail(f"no clang found under {prebuilt}/*/bin/")
    platform_prefix = {
        "darwin": "darwin",
        "linux": "linux",
        "win32": "windows",
        "cygwin": "windows",
    }.get(sys.platform)
    hosts.sort(
        key=lambda p: 0 if platform_prefix and p.name.startswith(platform_prefix) else 1
    )
    clang = hosts[0] / "bin" / exe
    if any(char.isspace() for char in str(clang)):
        fail(f"NDK path contains spaces, which the upstream Makefile cannot "
             f"handle: {clang}")
    return clang


def build_source(src_dir, clang):
    cc = f"{clang} --target={TARGET}"
    print(f"building with CC={cc}")
    try:
        result = subprocess.run(
            ["make", f"-j{os.cpu_count() or 1}", f"CC={cc}"], cwd=src_dir
        )
    except FileNotFoundError:
        fail("`make` was not found; install it and re-run")
    if result.returncode != 0:
        fail(f"make exited with status {result.returncode}")
    binary = src_dir / "build" / "chroot-ng"
    if not binary.is_file():
        fail(f"expected build output {binary} was not produced")
    return binary


def check_static_arm64_elf(path):
    """Pure-Python readelf equivalent: ELF64, AArch64, no PT_INTERP."""
    data = path.read_bytes()
    if len(data) < 64 or data[:4] != b"\x7fELF":
        fail(f"{path} is not an ELF file")
    if data[4] != 2 or data[5] != 1:
        fail(f"{path} is not a 64-bit little-endian ELF file")
    fields = ELF_HEADER.unpack_from(data, 0)
    etype, machine = fields[1], fields[2]
    phoff, phentsize, phnum = fields[5], fields[9], fields[10]
    if machine != EM_AARCH64:
        fail(f"{path}: ELF machine {machine} is not AArch64 ({EM_AARCH64})")
    if phoff + phnum * phentsize > len(data):
        fail(f"{path}: program headers are truncated")
    for index in range(phnum):
        p_type = PROGRAM_HEADER.unpack_from(data, phoff + index * phentsize)[0]
        if p_type == PT_INTERP:
            fail(f"{path}: has PT_INTERP, so it is not static")
    return ET_NAMES.get(etype, f"type {etype}")


def install_outputs(binary, outputs):
    for output in outputs:
        rel = Path(output)
        if rel.is_absolute() or ".." in rel.parts:
            fail(f"unsafe output path in registration: {output!r}")
        target = ROOT / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(binary, target)
        print(f"{output}: {target.stat().st_size} bytes")


def main():
    registration = load_registration()
    ndk = find_ndk()
    clang = find_clang(ndk)
    tarball = fetch_tarball(registration)
    src_dir = extract_tarball(tarball)
    binary = build_source(src_dir, clang)
    etype = check_static_arm64_elf(binary)
    print(f"ELF check: 64-bit AArch64, {etype}, static (no PT_INTERP)")
    install_outputs(binary, registration["outputs"])
    print(f"{registration['name']} {registration.get('version', '')} "
          f"({registration['commit'][:12]}) installed from {ndk}")


if __name__ == "__main__":
    try:
        main()
    except BuildError as error:
        print(f"build-chroot-ng: {error}", file=sys.stderr)
        sys.exit(1)

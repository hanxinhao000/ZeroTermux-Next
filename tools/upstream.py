#!/usr/bin/env python3
"""Register, check, update, prepare and verify upstream dependencies.

Every upstream the project builds on or downloads is registered in
upstream/<name>.json (see doc/upstreams.md for the format and the sync
flow). This script is the single entry point:

    list [--markdown] [--lang zh|en]  list registered upstreams and pinned versions
    check [name]                 query each upstream for its latest version
    update <name> [--version V]  pin a new version, verify checksums, regenerate
    prepare [name] [--plugins]   regenerate build artifacts from the registry
    verify <name>                run the locally runnable parts of its verify list
    source [name] [--out DIR]    pack upstream source + build scripts for release

Preparing git-source upstreams cross-compiles them with the Android NDK. The
version is pinned once as ndkVersion in app/build.gradle.kts and must be
installed under $ANDROID_HOME/ndk/<version>; it is never installed
automatically.

The Termux plugin apps (termux-api, termux-boot, ...) are git-source upstreams
too, built with their own Gradle wrapper instead of the NDK recipes: prepare
unpacks the pinned source, applies upstream/patches/<name>/, builds an unsigned
release APK and checks its 16 KB alignment. It needs JDK 17 and the Android SDK
packages the recipe names; the signature is added by the release flow.

Only the Python 3 standard library is used.
"""

import argparse
import fnmatch
import hashlib
import io
import json
import os
import posixpath
import re
import shlex
import shutil
import struct
import subprocess
import sys
import tarfile
import tempfile
import urllib.error
import urllib.parse
import urllib.request
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UPSTREAM_DIR = ROOT / "upstream"
PATCHES_DIR = UPSTREAM_DIR / "patches"
CACHE_DIR = ROOT / "build" / "upstream-cache"
SOURCE_OUT_DIR = ROOT / "build" / "source-packages"
JNILIBS_DIR = ROOT / "app" / "src" / "main" / "jniLibs"
# Source trees and logs of the Gradle-built Termux plugin apps. The plugins' settings.gradle
# (see upstream/patches/) refers to the library trees as siblings, so the directory names
# <name>-src are part of the contract.
ADDONS_DIR = ROOT / "build" / "termux-addons"

USER_AGENT = "zerotermux-next-upstream"
HTTP_TIMEOUT = 120

ARCH_TO_ABI = {"aarch64": "arm64-v8a", "x86_64": "x86_64"}
MACHINE = {"aarch64": 183, "x86_64": 62}  # EM_AARCH64, EM_X86_64
ET_NAMES = {0: "ET_NONE", 1: "ET_REL", 2: "ET_EXEC", 3: "ET_DYN", 4: "ET_CORE"}

KINDS = ("termux-package", "release-asset", "git-source")

# Deb package -> (path pattern below the Termux prefix inside data.tar, output name).
# A termux-package upstream without an entry here cannot be prepared; add its
# layout when registering it.
PACKAGE_LAYOUT = {
    "libtalloc": [
        ("lib/libtalloc.so.*", "libtalloc.so"),
    ],
    "libandroid-shmem": [
        ("lib/libandroid-shmem.so", "libandroid-shmem.so"),
    ],
}

PREFIX = "data/data/com.termux/files/usr/"
OLD_TALLOC = b"libtalloc.so.2"
NEW_TALLOC = b"libtalloc.so"

ELF_HEADER = struct.Struct("<16sHHIQQQIHHHHHH")
PROGRAM_HEADER = struct.Struct("<IIQQQQQQ")
DYNAMIC_ENTRY = struct.Struct("<qQ")

PT_LOAD = 1
PT_DYNAMIC = 2
PT_INTERP = 3
DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29
DT_NULL = 0

SHA256_HEX = re.compile(r"[0-9a-f]{64}")


class UpstreamError(Exception):
    pass


def fail(message):
    raise UpstreamError(message)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def http_get(url, timeout=HTTP_TIMEOUT):
    """GET [url] and return the body; raises UpstreamError on transport errors."""
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            return response.read()
    except (OSError, urllib.error.URLError) as error:
        fail(f"download failed for {url}: {error}")


def _stream_download(url, part):
    """Stream [url] into [part]; returns the SHA256 of what was written."""
    request = urllib.request.Request(url, headers={"User-Agent": USER_AGENT})
    digest = hashlib.sha256()
    try:
        with urllib.request.urlopen(request, timeout=HTTP_TIMEOUT) as response, open(
            part, "wb"
        ) as out:
            while True:
                chunk = response.read(1 << 20)
                if not chunk:
                    break
                digest.update(chunk)
                out.write(chunk)
    except OSError as error:
        part.unlink(missing_ok=True)
        fail(f"download failed for {url}: {error}")
    return digest.hexdigest()


def download(url, dest, expected_sha256):
    """Download [url] to [dest] through a .part file, verifying [expected_sha256].

    The checksum is mandatory: every caller knows the value it expects, and a
    cached file is only reused when it still matches.
    """
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and sha256_file(dest) == expected_sha256:
        return dest
    part = dest.with_name(dest.name + ".part")
    actual = _stream_download(url, part)
    if actual != expected_sha256:
        part.unlink(missing_ok=True)
        fail(f"SHA256 mismatch for {url}: expected {expected_sha256}, got {actual}")
    part.replace(dest)
    return dest


def fetch(url, dest):
    """Stream [url] to [dest] unverified, never reusing a cached file.

    For sources that publish no checksum (git-source tarballs): the caller
    records the downloaded digest as the new pin.
    """
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    dest.parent.mkdir(parents=True, exist_ok=True)
    part = dest.with_name(dest.name + ".part")
    _stream_download(url, part)
    part.replace(dest)
    return dest


def load_registries():
    """All upstream/*.json files, sorted by file name."""
    registries = []
    for path in sorted(UPSTREAM_DIR.glob("*.json")):
        try:
            reg = json.loads(path.read_text(encoding="utf-8"))
        except (OSError, json.JSONDecodeError) as error:
            fail(f"{path.name}: cannot parse JSON: {error}")
        if reg.get("name") != path.stem:
            fail(f"{path.name}: 'name' must match the file name")
        if reg.get("kind") not in KINDS:
            fail(f"{path.name}: unknown kind {reg.get('kind')!r}")
        for field in ("purpose", "notes"):
            value = reg.get(field)
            if value is None:
                continue
            if not (
                isinstance(value, dict)
                and isinstance(value.get("en"), str)
                and isinstance(value.get("zh"), str)
            ):
                fail(
                    f"{path.name}: '{field}' must be an object "
                    "with 'en' and 'zh' strings"
                )
        registries.append(reg)
    if not registries:
        fail(f"no registries found in {UPSTREAM_DIR}")
    return registries


def find_registry(name):
    for reg in load_registries():
        if reg["name"] == name:
            return reg
    known = ", ".join(reg["name"] for reg in load_registries())
    fail(f"unknown upstream {name!r}; registered: {known}")


# ---------------------------------------------------------------------------
# list


def localized(reg, field, lang):
    """Text field of [reg] in [lang]; bilingual fields are {"en": ..., "zh": ...}."""
    value = reg.get(field)
    if isinstance(value, dict):
        return value.get(lang) or ""
    return value or ""


def cmd_list(args):
    registries = load_registries()
    lang = args.lang
    if args.markdown:
        if lang == "zh":
            print("| 上游 | 类型 | 版本 | 用途 |")
        else:
            print("| Upstream | Kind | Version | Purpose |")
        print("| --- | --- | --- | --- |")
        for reg in registries:
            print(
                f"| {reg['name']} | {reg['kind']} | {reg.get('version', '')} | "
                f"{localized(reg, 'purpose', lang)} |"
            )
        return
    for reg in registries:
        print(
            f"{reg['name']:<20} {reg['kind']:<16} {reg.get('version', ''):<42} "
            f"{localized(reg, 'purpose', lang)}"
        )


# ---------------------------------------------------------------------------
# check


def github_repo(source):
    """'https://github.com/owner/repo' -> 'owner/repo'."""
    url = source.strip().rstrip("/")
    if url.endswith(".git"):
        url = url[: -len(".git")]
    match = re.match(r"https://github\.com/([^/]+)/([^/]+)$", url)
    if not match:
        fail(f"cannot derive a GitHub repository from source {source!r}")
    return f"{match.group(1)}/{match.group(2)}"


def codeload_tarball_url(repo, ref):
    return f"https://codeload.github.com/{repo}/tar.gz/{ref}"


def github_api(path):
    data = http_get(f"https://api.github.com{path}")
    try:
        return json.loads(data)
    except json.JSONDecodeError as error:
        fail(f"GitHub API {path}: bad JSON: {error}")


def termux_repo(reg):
    """The pool/ prefix shared by all file URLs is the repository base."""
    for entry in reg.get("files", {}).values():
        url = entry.get("url", "")
        if "/pool/" in url:
            return url.split("/pool/", 1)[0]
    fail(f"{reg['name']}: no files[].url with a /pool/ path to derive the repository")


_PACKAGES_CACHE = {}
_RELEASE_CACHE = {}

# Pinned public key for the Termux repository's InRelease signature: the
# termux-autobuilds.gpg shipped by termux-packages
# (https://github.com/termux/termux-packages/tree/master/packages/termux-keyring),
# signing key "Termux Releases (Termux automatic builds)", fingerprint
# CC72CF8BA7DBFA0182877D045A897D96E57CF20C.
TERMUX_KEYRING = ROOT / "tools" / "keys" / "termux-autobuilds.gpg"


def gpgv_verify(signed_file):
    """Verify a clearsigned file against the pinned Termux autobuilds key."""
    # An explicit --keyring replaces gpgv's default trustedkeys, so only this key counts.
    result = subprocess.run(
        ["gpgv", "--keyring", str(TERMUX_KEYRING), str(signed_file)],
        capture_output=True,
        text=True,
    )
    if result.returncode != 0:
        fail(f"{signed_file.name}: gpgv signature verification failed: {result.stderr.strip()}")


def release_file_hashes(repo):
    """{path: sha256} from dists/stable/InRelease after gpgv verification."""
    if repo in _RELEASE_CACHE:
        return _RELEASE_CACHE[repo]
    data = http_get(f"{repo}/dists/stable/InRelease")
    with tempfile.TemporaryDirectory(prefix="inrelease-") as tmp:
        signed = Path(tmp) / "InRelease"
        signed.write_bytes(data)
        gpgv_verify(signed)
    hashes = {}
    in_sha256 = False
    for line in data.decode("utf-8").splitlines():
        if line == "SHA256:":
            in_sha256 = True
            continue
        if not in_sha256:
            continue
        if not line.startswith(" "):
            break
        digest, _size, path = line.split()
        hashes[path] = digest
    _RELEASE_CACHE[repo] = hashes
    return hashes


def packages_index(repo, arch):
    """{package name: stanza fields} from the arch's Packages index.

    The index is only used after dists/stable/InRelease verifies with gpgv and
    the downloaded Packages matches the SHA256 listed under its signature.
    """
    key = (repo, arch)
    if key in _PACKAGES_CACHE:
        return _PACKAGES_CACHE[key]
    rel_path = f"main/binary-{arch}/Packages"
    expected = release_file_hashes(repo)[rel_path]
    repo_tag = hashlib.sha256(repo.encode()).hexdigest()[:12]
    path = download(
        f"{repo}/dists/stable/{rel_path}",
        CACHE_DIR / f"Packages-{repo_tag}-{arch}",
        expected,
    )
    text = path.read_text(encoding="utf-8", errors="replace")
    packages = {}
    for stanza in re.split(r"\n\s*\n", text):
        fields = {}
        for line in stanza.splitlines():
            field, sep, value = line.partition(":")
            if sep:
                fields[field.strip()] = value.strip()
        name = fields.get("Package")
        if name:
            packages[name] = fields
    _PACKAGES_CACHE[key] = packages
    return packages


def check_termux_package(reg):
    repo = termux_repo(reg)
    lines = []
    latest_versions = set()
    for arch in reg.get("files", {}):
        stanza = packages_index(repo, arch).get(reg["name"])
        if stanza is None:
            lines.append(f"  {arch}: 官方源中没有 {reg['name']} 包")
            continue
        latest_versions.add(stanza.get("Version", ""))
        lines.append(f"  {arch}: 最新 {stanza.get('Version', '?')}")
    return latest_versions, lines


def find_release_asset(assets, abi):
    """The release asset for [abi]; asset names must contain the abi name."""
    matches = [a for a in assets if abi in a.get("name", "")]
    if len(matches) != 1:
        fail(
            f"expected exactly one release asset for {abi!r}, found "
            f"{[a.get('name') for a in matches]}"
        )
    return matches[0]


def asset_sha256(asset):
    """The asset's sha256 digest; a release asset without one cannot be pinned."""
    digest = asset.get("digest") or ""
    if not digest.startswith("sha256:"):
        fail(f"release asset {asset.get('name')} has no sha256 digest")
    return digest[len("sha256:"):]


def github_release(repo, tag=None):
    if tag is None:
        return github_api(f"/repos/{repo}/releases/latest")
    return github_api(f"/repos/{repo}/releases/tags/{urllib.parse.quote(tag, safe='')}")


def check_release_asset(reg):
    repo = github_repo(reg["source"])
    release = github_release(repo)
    latest_tag = release.get("tag_name", "")
    lines = [f"  最新 release: {latest_tag}"]
    if latest_tag == reg.get("version"):
        assets = release.get("assets", [])
        for abi, entry in reg.get("files", {}).items():
            official = asset_sha256(find_release_asset(assets, abi))
            pinned = entry.get("sha256", "")
            if official != pinned:
                lines.append(f"  {abi}: 版本相同但 sha256 与 release digest 不一致")
    return {latest_tag}, lines


def check_git_source(reg):
    repo = github_repo(reg["source"])
    meta = github_api(f"/repos/{repo}")
    branch = meta.get("default_branch")
    if not branch:
        fail(f"{reg['name']}: cannot determine the default branch of {repo}")
    commit = github_api(f"/repos/{repo}/commits/{urllib.parse.quote(branch, safe='')}")
    sha = commit.get("sha", "")
    lines = [f"  {branch} 最新提交: {sha[:12]}"]
    tags = github_api(f"/repos/{repo}/tags?per_page=1")
    if tags:
        tag = tags[0]
        tag_sha = (tag.get("commit") or {}).get("sha", "")
        lines.append(f"  最新标签: {tag.get('name', '?')} ({tag_sha[:12]})")
    else:
        lines.append("  最新标签: 无")
    return {sha}, lines


def check_one(reg):
    kind = reg["kind"]
    if kind == "termux-package":
        return check_termux_package(reg)
    if kind == "release-asset":
        return check_release_asset(reg)
    if kind == "git-source":
        return check_git_source(reg)
    fail(f"{reg['name']}: unsupported kind {kind!r}")


def cmd_check(args):
    registries = (
        [find_registry(args.name)] if args.name else load_registries()
    )
    failures = 0
    for reg in registries:
        print(f"{reg['name']} ({reg['kind']})  当前: {reg.get('version', '')}")
        try:
            latest, lines = check_one(reg)
        except UpstreamError as error:
            failures += 1
            print(f"  检查失败: {error}")
            continue
        current = reg.get("version", "")
        if reg["kind"] == "git-source":
            pinned = reg.get("commit", "")
            verdict = (
                "已是最新"
                if any(s.startswith(pinned) for s in latest)
                else "可更新: " + ", ".join(s[:12] for s in sorted(latest))
            )
        else:
            verdict = (
                "已是最新"
                if latest == {current}
                else "可更新: " + ", ".join(sorted(latest))
            )
        print(f"  {verdict}")
        for line in lines:
            print(line)
    return 1 if failures else 0


# ---------------------------------------------------------------------------
# deb extraction (termux-package prepare)


def ar_members(data):
    """Parse an ar archive, yielding (name, body) for each member."""
    if not data.startswith(b"!<arch>\n"):
        fail("package is not an ar archive")
    members = []
    offset = 8
    string_table = b""
    while offset + 60 <= len(data):
        header = data[offset : offset + 60]
        if not header.strip(b"\x00 "):
            break
        if header[58:60] != b"`\n":
            fail("malformed ar member header")
        raw_name = header[0:16].decode("ascii").strip()
        try:
            size = int(header[48:58].decode("ascii").strip())
        except ValueError:
            fail("malformed ar member size")
        body = data[offset + 60 : offset + 60 + size]
        if len(body) != size:
            fail("truncated ar member")
        members.append((raw_name, body))
        offset += 60 + size + (size % 2)
    # Resolve GNU long names: "//" holds the string table, "/<offset>" refers in.
    resolved = []
    for raw_name, body in members:
        if raw_name == "//":
            string_table = body
            continue
        if raw_name.startswith("/") and raw_name[1:].isdigit():
            start = int(raw_name[1:])
            end = string_table.index(b"/\n", start)
            name = string_table[start:end].decode("utf-8")
        else:
            name = raw_name.rstrip("/")
        resolved.append((name, body))
    return resolved


def data_tar_body(deb_path):
    members = ar_members(deb_path.read_bytes())
    for name, body in members:
        if name.startswith("data.tar."):
            return name, body
    fail(f"{deb_path.name}: no data.tar member found")


def extract_prefix_files(deb_path):
    """Return {path below the Termux prefix: bytes} for regular files."""
    tar_name, tar_body = data_tar_body(deb_path)
    try:
        archive = tarfile.open(fileobj=io.BytesIO(tar_body), mode="r:*")
    except tarfile.TarError as error:
        fail(f"{deb_path.name}: cannot read {tar_name}: {error}")
    files = {}
    with archive:
        for member in archive.getmembers():
            if not member.isfile():
                continue
            name = member.name
            while name.startswith("./"):
                name = name[2:]
            name = posixpath.normpath(name)
            if name.startswith("/") or ".." in name.split("/"):
                fail(f"{deb_path.name}: unsafe path {member.name!r}")
            if not name.startswith(PREFIX):
                continue
            rel = name[len(PREFIX) :]
            content = archive.extractfile(member)
            if content is None:
                fail(f"{deb_path.name}: cannot read {member.name!r}")
            files[rel] = content.read()
    return files


class Elf64:
    """Minimal ELF64 little-endian view over a byte string."""

    def __init__(self, data):
        if len(data) < 64 or data[:4] != b"\x7fELF":
            fail("not an ELF file")
        if data[4] != 2 or data[5] != 1:
            fail("not an ELF64 little-endian file")
        fields = ELF_HEADER.unpack_from(data, 0)
        self.etype = fields[1]
        self.machine = fields[2]
        self.phoff = fields[5]
        self.phentsize = fields[9]
        self.phnum = fields[10]
        if self.phoff + self.phnum * self.phentsize > len(data):
            fail("program headers are truncated")
        self.loads = []
        self.dynamic = None
        self.has_interp = False
        for index in range(self.phnum):
            entry = self.phoff + index * self.phentsize
            p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = PROGRAM_HEADER.unpack_from(
                data, entry
            )
            if p_type == PT_LOAD:
                self.loads.append((p_vaddr, p_offset, p_filesz))
            elif p_type == PT_DYNAMIC:
                self.dynamic = (p_offset, p_filesz)
            elif p_type == PT_INTERP:
                self.has_interp = True

    def vaddr_to_offset(self, vaddr):
        for vaddr_base, offset, filesz in self.loads:
            if vaddr_base <= vaddr < vaddr_base + filesz:
                return offset + (vaddr - vaddr_base)
        fail(f"virtual address {vaddr:#x} is outside all PT_LOAD segments")

    def dynamic_entries(self, data):
        if self.dynamic is None:
            return []
        offset, size = self.dynamic
        entries = []
        for index in range(0, size, DYNAMIC_ENTRY.size):
            tag, value = DYNAMIC_ENTRY.unpack_from(data, offset + index)
            entries.append((offset + index, tag, value))
            if tag == DT_NULL:
                break
        return entries


def read_cstr(data, offset, limit):
    end = data.find(b"\x00", offset, limit)
    if end < 0:
        fail("unterminated string in .dynstr")
    return data[offset:end]


def dynamic_strings(data, elf):
    """Return {needed: [...], soname: [...], runpath: [...]} as bytes."""
    result = {"needed": [], "soname": [], "runpath": []}
    strtab_vaddr = strtab_size = None
    entries = elf.dynamic_entries(data)
    for _, tag, value in entries:
        if tag == DT_STRTAB:
            strtab_vaddr = value
        elif tag == DT_STRSZ:
            strtab_size = value
    if strtab_vaddr is None or strtab_size is None:
        fail("dynamic section lacks DT_STRTAB or DT_STRSZ")
    strtab = elf.vaddr_to_offset(strtab_vaddr)
    limit = strtab + strtab_size
    for _, tag, value in entries:
        pos = strtab + value
        if tag == DT_NEEDED:
            result["needed"].append(read_cstr(data, pos, limit))
        elif tag == DT_SONAME:
            result["soname"].append(read_cstr(data, pos, limit))
        elif tag in (DT_RPATH, DT_RUNPATH):
            result["runpath"].append(read_cstr(data, pos, limit))
    return result


def rewrite_elf(data, arch):
    """Rename the talloc dependency and drop the Termux RUNPATH.

    New names are shorter than the originals, so they are written in place
    inside .dynstr and padded with NUL; section layout is untouched.
    """
    elf = Elf64(data)
    if elf.machine != MACHINE[arch]:
        fail(f"ELF machine {elf.machine} does not match {arch}")
    if elf.dynamic is None:
        return data, None

    strtab_vaddr = strtab_size = None
    entries = elf.dynamic_entries(data)
    for _, tag, value in entries:
        if tag == DT_STRTAB:
            strtab_vaddr = value
        elif tag == DT_STRSZ:
            strtab_size = value
    if strtab_vaddr is None or strtab_size is None:
        fail("dynamic section lacks DT_STRTAB or DT_STRSZ")
    strtab = elf.vaddr_to_offset(strtab_vaddr)
    limit = strtab + strtab_size

    buffer = bytearray(data)
    renamed = emptied = 0
    for _, tag, value in entries:
        pos = strtab + value
        if tag in (DT_NEEDED, DT_SONAME):
            current = read_cstr(buffer, pos, limit)
            if current == OLD_TALLOC:
                if len(NEW_TALLOC) >= len(current):
                    fail("replacement name is not shorter than the original")
                buffer[pos : pos + len(NEW_TALLOC) + 1] = NEW_TALLOC + b"\x00"
                renamed += 1
        elif tag in (DT_RPATH, DT_RUNPATH) and buffer[pos] != 0:
            buffer[pos] = 0
            emptied += 1

    # Parse the result again to confirm the rewrite took effect.
    updated = Elf64(bytes(buffer))
    strings = dynamic_strings(bytes(buffer), updated)
    leftovers = [s for s in strings["needed"] + strings["soname"] if s == OLD_TALLOC]
    if leftovers or any(strings["runpath"]):
        fail("ELF rewrite verification failed")
    return bytes(buffer), {
        "renamed": renamed,
        "runpaths_cleared": emptied,
        "needed": strings["needed"],
        "soname": strings["soname"],
        "runpath": strings["runpath"],
    }


def pick_member(files, pattern, deb_name):
    matches = [rel for rel in files if fnmatch.fnmatchcase(rel, pattern)]
    if len(matches) != 1:
        fail(f"{deb_name}: pattern {pattern!r} matched {len(matches)} files")
    return matches[0]


def file_url(reg, abi):
    """Download URL for [abi]: the project's archive when present, else upstream."""
    archive = reg.get("archive") or {}
    if abi in archive:
        return archive[abi]
    return reg["files"][abi]["url"]


def prepare_termux_package(reg):
    """Download the pinned debs and write the jniLibs outputs for one upstream."""
    name = reg["name"]
    if name not in PACKAGE_LAYOUT:
        fail(
            f"{name} is a termux-package but has no layout in tools/upstream.py; "
            "add its deb member patterns when registering it"
        )
    for abi, entry in reg.get("files", {}).items():
        if abi not in ARCH_TO_ABI:
            fail(f"{name}: unsupported architecture {abi!r}")
        target_abi = ARCH_TO_ABI[abi]
        url = file_url(reg, abi)
        deb_path = CACHE_DIR / Path(urllib.parse.urlparse(url).path).name
        download(url, deb_path, entry["sha256"])
        files = extract_prefix_files(deb_path)
        for pattern, output_name in PACKAGE_LAYOUT[name]:
            rel = pick_member(files, pattern, deb_path.name)
            content = files[rel]
            content, info = rewrite_elf(content, abi)
            target = JNILIBS_DIR / target_abi / output_name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(content)
            if info is None:
                print(f"{target_abi}/{output_name}: {len(content)} bytes (static, unchanged)")
            else:
                print(
                    f"{target_abi}/{output_name}: {len(content)} bytes, "
                    f"renamed={info['renamed']}, runpaths_cleared={info['runpaths_cleared']}, "
                    f"needed={[s.decode() for s in info['needed']]}, "
                    f"soname={[s.decode() for s in info['soname']]}, "
                    f"runpath={[s.decode() for s in info['runpath']]}"
                )


# ---------------------------------------------------------------------------
# git-source prepare (Android NDK cross-compile)


NDK_API_LEVEL = 26  # matches minSdk


def ndk_target(arch):
    """NDK clang --target triple for [arch] (aarch64)."""
    return f"{arch}-linux-android{NDK_API_LEVEL}"


# git-source upstream -> build recipe. "make" runs the upstream Makefile for
# the listed arches; "clang" compiles every
# source matching "sources" globs directly with the NDK clang (ruri's CMake
# build needs libraries the NDK does not ship, and its sources need no
# generated files); "shared" compiles "sources" (*.c) with clang and
# "cpp_sources" (*.cpp/*.cc) with clang++ into one shared library per arch
# (termlib's libvterm plus its JNI wrapper). "defines" are extra -D flags,
# "ldflags" extra linker flags, "libs" extra -l names, "includes" extra -I
# directories relative to the source root, "output" the binary name below the
# per-arch build directory, "elf" the ELF shape check ("static" without
# PT_INTERP, "pie" ET_DYN with PT_INTERP, "shared" ET_DYN without PT_INTERP).
# Like PACKAGE_LAYOUT, a git-source upstream without an entry cannot be
# prepared; add its recipe when registering it.
#
# ldflags carries -Wl,-z,max-page-size=16384 for every git-source build:
# Android 15 devices with 16 KB pages and the store listing rules require
# every packaged .so to have LOAD segments aligned to 16 KB, which
# checkNativeAlignment verifies. It is harmless on NDKs that already default
# to it and required on the ones that do not.
#
# Optional make-only fields:
#   "make_dir"    directory holding the Makefile, relative to the source root
#   "deps"        termux-package upstreams whose pinned debs provide headers
#                 and libraries; each is unpacked under build/<name>-deps/<abi>/
#                 and contributes -I<dir>/include and -L<dir>/lib
#   "version_define"  add -DVERSION="<registry version>" to CPPFLAGS
#   "env"         extra environment variables for make
#   "tools"       names materialized as llvm-<name> from the NDK bin directory
#                 and prepended to PATH (e.g. "readelf" for GNUmakefile rules)
#   "members"     {installed file name: {"path", "elf", "rewrite_elf"}} for
#                 recipes producing several outputs; "path" is relative to the
#                 source root, "elf" is "static" (no PT_INTERP), "pie"
#                 (ET_DYN with PT_INTERP) or "shared" (ET_DYN, no PT_INTERP),
#                 "rewrite_elf" applies the talloc/RUNPATH rewrite used for
#                 Termux packages
#   "cpp_sources" globs for C++ sources, compiled by clang++ ("shared" tool)
#   "includes"    include directories relative to the source root (-I)
#   "libs"        library names to link with -l ("shared" tool)
#   "project_sources"  globs for C sources of this repository (repo-relative),
#                 compiled into the same shared library ("shared" tool); used by
#                 quickjs-ng, whose JNI glue is this project's own code
#   "sources_out" {"java", "res", "dest"}: copy the patched tree's Kotlin
#                 sources and resources into dest (repo-relative, gitignored)
#                 so Gradle can compile them; used by termlib, whose AAR
#                 carried prebuilt classes the app now builds from source
GIT_SOURCE_BUILD = {
    "chroot-ng": {
        "tool": "make",
        "arches": ["aarch64"],
        "ldflags": ["-Wl,-z,max-page-size=16384"],
        "output": "build/chroot-ng",
    },
    "ruri": {
        "tool": "clang",
        "arches": ["aarch64"],
        "sources": ["src/**/*.c"],
        "defines": ["DISABLE_LIBCAP", "DISABLE_LIBSECCOMP"],
        "ldflags": ["-Wl,-z,max-page-size=16384"],
        "output": "ruri",
    },
    "termlib": {
        "tool": "shared",
        "arches": ["aarch64", "x86_64"],
        "sources": ["lib/src/main/cpp/libvterm/src/*.c"],
        "cpp_sources": ["lib/src/main/cpp/Terminal.cpp"],
        "includes": [
            "lib/src/main/cpp",
            "lib/src/main/cpp/libvterm/include",
        ],
        "defines": ["VTERM_STATIC"],
        "libs": ["android", "log"],
        # The Maven AAR statically linked libc++; NDK clang++ defaults to
        # libc++_shared.so, which the app does not ship.
        "ldflags": ["-Wl,-z,max-page-size=16384", "-static-libstdc++"],
        "output": "libjni_cb_term.so",
        "elf": "shared",
        # The same sources built for the host JVM, so the unit tests can run
        # termlib's libvterm against the official emulator (see build_host_shared).
        "host_output": "app/build/termlib-host/",
        # The app compiles termlib's Kotlin sources and merges its resources
        # itself; prepare copies the patched tree into this gitignored dir.
        "sources_out": {
            "java": "lib/src/main/java",
            "res": "lib/src/main/res",
            "dest": "app/build/upstream-src/termlib",
        },
    },
    # Source-only reference for the JVM parity tests: nothing is compiled or
    # packaged, prepare only copies the emulator's Java sources for the unit-test
    # source set (no NDK needed).
    "termux-app": {
        "tool": "sources",
        "arches": [],
        "sources_out": {
            "java": "terminal-emulator/src/main/java",
            "dest": "app/build/upstream-src/termux-app-emulator",
        },
    },
    "quickjs-ng": {
        "tool": "shared",
        "arches": ["aarch64"],
        # The engine without quickjs-libc: no std or os module reaches files or processes.
        "sources": ["quickjs.c", "libregexp.c", "libunicode.c", "dtoa.c"],
        "project_sources": ["app/src/main/cpp/js/*.c"],
        "includes": ["."],
        "defines": ["_GNU_SOURCE"],
        "libs": ["m"],
        "ldflags": ["-Wl,-z,max-page-size=16384"],
        "output": "libztjs.so",
        "elf": "shared",
    },
    "proot": {
        "tool": "make",
        "arches": ["aarch64"],
        "make_dir": "src",
        "deps": ["libtalloc", "libandroid-shmem"],
        "defines": ["ARG_MAX=131072"],
        "version_define": True,
        "env": {
            "PROOT_WITH_LIBANDROID_SHMEM": "true",
            # The codebase predates C99 implicit-declaration errors; the
            # tree's own patches fix the real cases, this covers stragglers.
            "CFLAGS": "-Wno-error=implicit-function-declaration",
        },
        # readelf feeds loader-info.awk, objcopy/objdump/strip build the
        # loader blobs embedded into libproot.so (the Makefile's default
        # goal produces them through the wrapped-object rules).
        "tools": ["readelf", "objcopy", "objdump", "strip"],
        "ldflags": ["-Wl,-z,max-page-size=16384"],
        "members": {
            "libproot.so": {
                "path": "src/proot",
                "elf": "pie",
                "rewrite_elf": True,
            },
            "libproot_loader.so": {
                "path": "src/loader/loader",
                "elf": "static",
            },
        },
    },
    # Gradle-built Termux plugin apps. "gradle-library" trees are only unpacked and patched;
    # the plugin apps include them as modules, so nothing is fetched from JitPack. Fields:
    #   "libs"         library upstreams the app includes (extracted next to it first)
    #   "build_tools"  Android SDK build-tools version the app's Android Gradle plugin uses
    #   "ndk"          the app's libraries compile native code: pass the pinned NDK version
    #   "gradle_properties"  -P properties the upstream build expected from its own root
    #   "apk"          glob of the built release APK below the source root
    "termux-am-library": {"tool": "gradle-library"},
    "termux-shared": {
        "tool": "gradle-library",
        "ndk": True,
        # AGP 8 turned off transitive R classes; termux-shared reads appcompat styles from its own R.
        "gradle_properties": {"markwonVersion": "4.6.2", "android.nonTransitiveRClass": "false"},
    },
    "termux-api": {
        "tool": "gradle-app",
        "libs": ["termux-shared", "termux-am-library"],
        "build_tools": "34.0.0",
        "apk": "app/build/outputs/apk/release/*.apk",
    },
    "termux-boot": {
        "tool": "gradle-app",
        "libs": [],
        "build_tools": "34.0.0",
        "apk": "app/build/outputs/apk/release/*.apk",
    },
    "termux-float": {
        "tool": "gradle-app",
        "libs": ["termux-shared", "termux-am-library"],
        "build_tools": "34.0.0",
        "apk": "app/build/outputs/apk/release/*.apk",
    },
    "termux-tasker": {
        "tool": "gradle-app",
        "libs": ["termux-shared", "termux-am-library"],
        "build_tools": "34.0.0",
        "apk": "app/build/outputs/apk/release/*.apk",
    },
    "termux-widget": {
        "tool": "gradle-app",
        "libs": ["termux-shared", "termux-am-library"],
        "build_tools": "34.0.0",
        "apk": "app/build/outputs/apk/release/*.apk",
    },
}


def required_ndk_version():
    """The NDK version pinned as ndkVersion in app/build.gradle.kts."""
    text = (ROOT / "app" / "build.gradle.kts").read_text(encoding="utf-8")
    return re.search(r'^\s*ndkVersion\s*=\s*"([^"]+)"', text, re.MULTILINE).group(1)


def find_android_sdk():
    """The Android SDK directory named by $ANDROID_HOME (or $ANDROID_SDK_ROOT)."""
    for variable in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        value = os.environ.get(variable)
        if value and Path(value).is_dir():
            return Path(value)
    fail("the Android SDK was not found: set ANDROID_HOME to the SDK directory "
         "(command line tools: https://developer.android.com/studio#command-tools)")


def find_ndk():
    """The NDK pinned in app/build.gradle.kts under $ANDROID_HOME/ndk.

    Same rule as AGP: exactly $ANDROID_HOME/ndk/<ndkVersion>, nothing else.
    """
    version = required_ndk_version()
    ndk = find_android_sdk() / "ndk" / version
    if not ndk.is_dir():
        fail(
            f"Android NDK {version} is not installed under $ANDROID_HOME/ndk/ "
            "(ndkVersion in app/build.gradle.kts). Install it with "
            f'sdkmanager "ndk;{version}" and re-run'
        )
    return ndk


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
    return clang


def find_clangxx(ndk):
    """The NDK's clang++ next to [find_clang]'s clang (same host pick)."""
    prebuilt = ndk / "toolchains" / "llvm" / "prebuilt"
    exe = "clang++.exe" if os.name == "nt" else "clang++"
    hosts = sorted(p for p in prebuilt.iterdir() if (p / "bin" / exe).is_file())
    if not hosts:
        fail(f"no clang++ found under {prebuilt}/*/bin/")
    platform_prefix = {
        "darwin": "darwin",
        "linux": "linux",
        "win32": "windows",
        "cygwin": "windows",
    }.get(sys.platform)
    hosts.sort(
        key=lambda p: 0 if platform_prefix and p.name.startswith(platform_prefix) else 1
    )
    return hosts[0] / "bin" / exe


def safe_member_name(name):
    rel = name
    while rel.startswith("./"):
        rel = rel[2:]
    norm = posixpath.normpath(rel)
    if norm.startswith("/") or norm == ".." or norm.startswith("../"):
        fail(f"unsafe path in source archive: {name!r}")
    return norm


def extract_git_source(archive_path, src_dir):
    """Extract into [src_dir] and return the directory holding the Makefile."""
    if src_dir.exists():
        try:
            shutil.rmtree(src_dir)
        except OSError as error:
            fail(f"cannot clean {src_dir}: {error}")
    src_dir.mkdir(parents=True)
    with tarfile.open(archive_path, "r:gz") as archive:
        members = archive.getmembers()
        for member in members:
            safe_member_name(member.name)
        for member in members:
            rel = safe_member_name(member.name)
            target = src_dir.joinpath(*rel.split("/"))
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
    entries = [path for path in src_dir.iterdir()]
    if len(entries) == 1 and entries[0].is_dir():
        return entries[0]
    if (src_dir / "Makefile").is_file():
        return src_dir
    fail("cannot locate the source root inside the extracted archive")


def apply_patches(name, src_dir):
    """Apply this project's patches to an extracted git-source tree.

    Patches live in upstream/patches/<name>/*.patch, generated with
    `git diff` at the upstream source root so they apply with -p1. They run
    in file-name order; a patch that no longer applies fails the prepare.
    """
    patch_dir = PATCHES_DIR / name
    if not patch_dir.is_dir():
        return
    patches = sorted(patch_dir.glob("*.patch"))
    src_path = Path(src_dir).resolve()
    # Prevent git from discovering the outer project repository when src_dir
    # lives inside build/, which would otherwise ignore patch paths silently.
    env = os.environ.copy()
    env["GIT_CEILING_DIRECTORIES"] = str(src_path.parent)
    for patch in patches:
        result = subprocess.run(
            ["git", "apply", "--whitespace=nowarn", str(patch)],
            cwd=src_path,
            env=env,
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            detail = result.stderr.strip() or result.stdout.strip()
            fail(f"{name}: patch {patch.name} does not apply cleanly: {detail}")
        verify = subprocess.run(
            ["git", "apply", "--check", "--reverse", str(patch)],
            cwd=src_path,
            env=env,
            capture_output=True,
            text=True,
        )
        if verify.returncode != 0:
            detail = verify.stderr.strip() or verify.stdout.strip()
            fail(f"{name}: patch {patch.name} did not take effect: {detail}")
        print(f"{name}: applied {patch.name}")


def materialize_deb_dep(name, arch):
    """Unpack a termux-package upstream's pinned deb for build-time use.

    The files land below build/<name>-deps/<arch>/ with the same layout as
    the Termux prefix (include/, lib/, ...). Debs ship only the versioned
    library (libtalloc.so.2.5.0); linkers look for lib<name>.so, so a copy
    under that name is added when missing.
    """
    reg = find_registry(name)
    if reg["kind"] != "termux-package":
        fail(f"{name}: build dep must be a termux-package upstream")
    if arch not in reg.get("files", {}):
        fail(f"{name}: no {arch} package registered for build dep {name}")
    dest = ROOT / "build" / f"{name}-deps" / arch
    url = file_url(reg, arch)
    deb_path = CACHE_DIR / Path(urllib.parse.urlparse(url).path).name
    download(url, deb_path, reg["files"][arch]["sha256"])
    files = extract_prefix_files(deb_path)
    for rel, content in files.items():
        target = dest.joinpath(*rel.split("/"))
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(content)
    libdir = dest / "lib"
    if libdir.is_dir():
        for so in sorted(libdir.glob("lib*.so.*")):
            alias = libdir / (so.name.split(".so.", 1)[0] + ".so")
            if not alias.exists():
                alias.write_bytes(so.read_bytes())
    return dest


def materialize_ndk_tool(clang, tool, dest_dir):
    """Copy the NDK's llvm-<tool> next to [clang] as <tool>[.exe] for PATH."""
    exe = ".exe" if os.name == "nt" else ""
    source = clang.parent / f"llvm-{tool}{exe}"
    if not source.is_file():
        fail(f"NDK tool llvm-{tool} not found at {source}")
    dest_dir.mkdir(parents=True, exist_ok=True)
    target = dest_dir / f"{tool}{exe}"
    if not target.is_file() or target.stat().st_size != source.stat().st_size:
        shutil.copyfile(source, target)
    # copyfile keeps no mode bits; the Makefile invokes these by name.
    os.chmod(target, 0o755)
    return dest_dir


def build_make_source(src_dir, clang, arch, spec, version, name):
    if any(char.isspace() for char in str(clang)):
        fail(f"NDK path contains spaces, which the upstream Makefile cannot "
             f"handle: {clang}")
    cc = f"{clang} --target={ndk_target(arch)}"
    print(f"building with CC={cc}")
    env = dict(os.environ)
    cppflags = []
    ldflags = []
    for dep in spec.get("deps", []):
        dep_root = materialize_deb_dep(dep, arch)
        cppflags.append(f"-I{dep_root / 'include'}")
        ldflags.append(f"-L{dep_root / 'lib'}")
    for define in spec.get("defines", []):
        cppflags.append(f"-D{define}")
    if spec.get("version_define") and version:
        cppflags.append(f'-DVERSION=\\"{version}\\"')
    ldflags += spec.get("ldflags", [])
    # Makefile assignments like `CPPFLAGS += ...` extend these env values;
    # a command-line variable would replace the upstream's own flags.
    if cppflags:
        env["CPPFLAGS"] = " ".join(cppflags)
    if ldflags:
        env["LDFLAGS"] = " ".join(ldflags)
    env.update(spec.get("env", {}))
    tool_dirs = []
    for tool in spec.get("tools", []):
        tool_dirs.append(materialize_ndk_tool(
            clang, tool, ROOT / "build" / f"{name}-tools"))
    if tool_dirs:
        env["PATH"] = os.pathsep.join(
            [str(path) for path in tool_dirs] + [env.get("PATH", "")])
    make_dir = src_dir / spec.get("make_dir", ".")
    command = ["make", f"-j{os.cpu_count() or 1}", f"CC={cc}"]
    try:
        result = subprocess.run(command, cwd=make_dir, env=env)
    except FileNotFoundError:
        fail("`make` was not found; install it and re-run")
    if result.returncode != 0:
        fail(f"make exited with status {result.returncode}")
    if "output" in spec:
        binary = src_dir / spec["output"]
        if not binary.is_file():
            fail(f"expected build output {binary} was not produced")
        return binary
    return None


def glob_sources(src_dir, name, patterns):
    sources = []
    for pattern in patterns:
        found = sorted(src_dir.glob(pattern))
        if not found:
            fail(f"{name}: no sources match {pattern!r}")
        sources.extend(found)
    return sources


def build_clang_source(src_dir, clang, arch, spec, name):
    """Compile [spec]'s sources with the NDK clang into a static binary."""
    sources = glob_sources(src_dir, name, spec["sources"])
    build_dir = src_dir / "build" / arch
    binary = build_dir / spec["output"]
    build_dir.mkdir(parents=True, exist_ok=True)
    cmd = [
        str(clang),
        f"--target={ndk_target(arch)}",
        "-O2", "-DNDEBUG", "-w",
        "-fstack-protector-strong", "-fdata-sections", "-ffunction-sections",
        "-D_FILE_OFFSET_BITS=64",
        *(f"-D{define}" for define in spec.get("defines", [])),
        "-static", "-pthread",
        "-Wl,--gc-sections", "-Wl,--build-id=sha1",
        "-Wl,-z,noexecstack", "-Wl,--strip-all",
        *spec.get("ldflags", []),
        "-o", str(binary),
        *(str(source) for source in sources),
    ]
    print(f"building {name} for {arch}: {clang} --target={ndk_target(arch)}")
    result = subprocess.run(cmd, cwd=src_dir)
    if result.returncode != 0:
        fail(f"clang exited with status {result.returncode} for {arch}")
    if not binary.is_file():
        fail(f"expected build output {binary} was not produced")
    return binary


def build_host_shared(src_dir, spec, name):
    """Build the shared library for the host JVM that the unit tests load.

    Same C and C++ sources as the Android build, compiled with the host
    compiler against this JDK's JNI headers. The Android-only libraries are
    left out; Terminal.cpp selects its logging by __ANDROID__ itself.
    """
    cc = os.environ.get("CC") or shutil.which("clang") or shutil.which("cc")
    cxx = os.environ.get("CXX") or shutil.which("clang++") or shutil.which("c++")
    javac = shutil.which("javac")
    if not cc or not cxx:
        fail(f"{name}: host build needs a C and a C++ compiler (clang/cc and clang++/c++)")
    java_home = os.environ.get("JAVA_HOME")
    if not java_home:
        if not javac:
            fail(f"{name}: host build needs JAVA_HOME or javac on PATH for the JNI headers")
        java_home = str(Path(os.path.realpath(javac)).parents[1])
    jni_include = Path(java_home) / "include"
    platform = {"darwin": "darwin", "linux": "linux", "win32": "win32"}.get(sys.platform)
    if platform is None or not jni_include.is_dir():
        fail(f"{name}: no JNI headers under {jni_include} for platform {sys.platform}")
    c_sources = glob_sources(src_dir, name, spec["sources"])
    cpp_sources = glob_sources(src_dir, name, spec["cpp_sources"])
    build_dir = src_dir / "build" / "host"
    build_dir.mkdir(parents=True, exist_ok=True)
    common = [
        "-O2", "-DNDEBUG", "-w", "-fPIC",
        *(f"-D{define}" for define in spec.get("defines", [])),
        *(f"-I{src_dir / include}" for include in spec.get("includes", [])),
        f"-I{jni_include}", f"-I{jni_include / platform}",
    ]
    objects = []
    for index, source in enumerate(c_sources):
        obj = build_dir / f"{source.stem}.{index}.o"
        result = subprocess.run([cc, *common, "-c", str(source), "-o", str(obj)], cwd=src_dir)
        if result.returncode != 0:
            fail(f"{cc} exited with status {result.returncode} for host build: {source.name}")
        objects.append(obj)
    for index, source in enumerate(cpp_sources):
        obj = build_dir / f"{source.stem}.cpp{index}.o"
        cmd = [cxx, *common, "-std=c++17", "-c", str(source), "-o", str(obj)]
        result = subprocess.run(cmd, cwd=src_dir)
        if result.returncode != 0:
            fail(f"{cxx} exited with status {result.returncode} for host build: {source.name}")
        objects.append(obj)
    # The JVM looks for the platform's own file name (libX.dylib on macOS), so the output
    # follows sys.platform; the folder is what the Gradle test task points java.library.path at.
    host_dir = ROOT / spec["host_output"]
    host_out = host_dir / ("libjni_cb_term.dylib" if sys.platform == "darwin" else "libjni_cb_term.so")
    host_dir.mkdir(parents=True, exist_ok=True)
    cmd = [cxx, "-shared", "-o", str(host_out), *(str(obj) for obj in objects)]
    result = subprocess.run(cmd, cwd=src_dir)
    if result.returncode != 0:
        fail(f"{cxx} exited with status {result.returncode} linking the host library")
    print(f"{name}: host library for the unit tests at {host_out.relative_to(ROOT)}")
    return host_out


def build_shared_source(src_dir, clang, clangxx, arch, spec, name):
    """Compile [spec]'s C sources with clang and C++ sources with clang++
    into one shared library below build/<arch>/."""
    c_sources = glob_sources(src_dir, name, spec["sources"])
    c_sources += glob_sources(ROOT, name, spec.get("project_sources", []))
    cpp_sources = glob_sources(src_dir, name, spec.get("cpp_sources", []))
    build_dir = src_dir / "build" / arch
    build_dir.mkdir(parents=True, exist_ok=True)
    common = [
        f"--target={ndk_target(arch)}",
        "-O2", "-DNDEBUG", "-w",
        "-fPIC", "-fstack-protector-strong", "-fdata-sections", "-ffunction-sections",
        "-D_FILE_OFFSET_BITS=64",
        *(f"-D{define}" for define in spec.get("defines", [])),
        *(f"-I{src_dir / include}" for include in spec.get("includes", [])),
    ]
    objects = []
    for index, source in enumerate(c_sources):
        obj = build_dir / f"{source.stem}.{index}.o"
        cmd = [str(clang), *common, "-c", str(source), "-o", str(obj)]
        result = subprocess.run(cmd, cwd=src_dir)
        if result.returncode != 0:
            fail(f"clang exited with status {result.returncode} for {arch}: {source.name}")
        objects.append(obj)
    for index, source in enumerate(cpp_sources):
        obj = build_dir / f"{source.stem}.cpp{index}.o"
        cmd = [
            str(clangxx), *common, "-std=c++17",
            "-c", str(source), "-o", str(obj),
        ]
        result = subprocess.run(cmd, cwd=src_dir)
        if result.returncode != 0:
            fail(f"clang++ exited with status {result.returncode} for {arch}: {source.name}")
        objects.append(obj)
    binary = build_dir / spec["output"]
    # Without C++ objects clang links: clang++ would add libc++_shared.so, which the app
    # does not ship.
    linker = clangxx if cpp_sources else clang
    cmd = [
        str(linker),
        f"--target={ndk_target(arch)}",
        "-shared",
        "-Wl,--gc-sections", "-Wl,--build-id=sha1",
        "-Wl,-z,noexecstack", "-Wl,--strip-all",
        *spec.get("ldflags", []),
        "-o", str(binary),
        *(str(obj) for obj in objects),
        *(f"-l{lib}" for lib in spec.get("libs", [])),
    ]
    print(f"building {name} for {arch}: {linker} --target={ndk_target(arch)}")
    result = subprocess.run(cmd, cwd=src_dir)
    if result.returncode != 0:
        fail(f"{Path(linker).name} exited with status {result.returncode} for {arch}")
    if not binary.is_file():
        fail(f"expected build output {binary} was not produced")
    return binary


def build_git_source(src_dir, clang, clangxx, name, version):
    """Cross-compile the pinned source; returns {arch: built binary path}.

    Recipes with "members" instead of "output" produce several binaries;
    their paths are resolved from the member spec in prepare_git_source.
    """
    spec = GIT_SOURCE_BUILD.get(name)
    if spec is None:
        fail(f"{name} is a git-source but has no build recipe in "
             "tools/upstream.py; add its layout when registering it")
    if "output" not in spec and "members" not in spec:
        fail(f"{name}: build recipe needs 'output' or 'members'")
    tool = spec["tool"]
    binaries = {}
    for arch in spec["arches"]:
        if tool == "make":
            binary = build_make_source(src_dir, clang, arch, spec, version, name)
            if binary is not None:
                binaries[arch] = binary
        elif tool == "clang":
            binaries[arch] = build_clang_source(src_dir, clang, arch, spec, name)
        elif tool == "shared":
            binaries[arch] = build_shared_source(
                src_dir, clang, clangxx, arch, spec, name)
        else:
            fail(f"{name}: unknown build tool {tool!r}")
    return binaries


def check_elf_kind(path, arch, kind):
    """Pure-Python readelf equivalent: ELF64, machine for [arch], [kind] shape.

    "static" rejects PT_INTERP (a self-contained executable); "pie" requires
    ET_DYN with PT_INTERP (a position-independent executable); "shared"
    requires ET_DYN without PT_INTERP (a loadable library).
    """
    elf = Elf64(path.read_bytes())
    if elf.machine != MACHINE[arch]:
        fail(f"{path}: ELF machine {elf.machine} does not match {arch}")
    if kind == "static":
        if elf.has_interp:
            fail(f"{path}: has PT_INTERP, so it is not static")
    elif kind == "pie":
        if elf.etype != 3 or not elf.has_interp:
            fail(f"{path}: expected a PIE executable (ET_DYN with PT_INTERP)")
    elif kind == "shared":
        if elf.etype != 3 or elf.has_interp:
            fail(f"{path}: expected a shared library (ET_DYN without PT_INTERP)")
    else:
        fail(f"unknown elf kind {kind!r}")
    return ET_NAMES.get(elf.etype, f"type {elf.etype}")


def output_arch(output):
    """The CPU arch a jniLibs output targets, read from its <abi> directory."""
    parts = Path(output).parts
    if "jniLibs" in parts:
        index = parts.index("jniLibs")
        if index + 1 < len(parts):
            abi = parts[index + 1]
            for arch, known_abi in ARCH_TO_ABI.items():
                if abi == known_abi:
                    return arch
    fail(f"cannot tell which architecture {output!r} targets; "
         "git-source outputs must live under jniLibs/<abi>/")


def install_output_bytes(data, output):
    rel = Path(output)
    if rel.is_absolute() or ".." in rel.parts:
        fail(f"unsafe output path in registration: {output!r}")
    target = ROOT / rel
    target.parent.mkdir(parents=True, exist_ok=True)
    target.write_bytes(data)
    print(f"{output}: {len(data)} bytes")


def install_outputs(binary, outputs):
    for output in outputs:
        rel = Path(output)
        if rel.is_absolute() or ".." in rel.parts:
            fail(f"unsafe output path in registration: {output!r}")
        target = ROOT / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(binary, target)
        print(f"{output}: {target.stat().st_size} bytes")


def prepare_release_asset(reg):
    """Download the pinned release assets and install the outputs naming each ABI.

    The verified files stay in the cache under their release file names; an output
    path that contains the abi name receives that abi's file. Registries without
    outputs (termux-bootstrap) only get the cache download and sha256 check.
    """
    outputs = reg.get("outputs", [])
    claimed = set()
    for abi, entry in reg.get("files", {}).items():
        url = file_url(reg, abi)
        cached = download(
            url,
            CACHE_DIR / Path(urllib.parse.urlparse(url).path).name,
            entry["sha256"],
        )
        targets = [output for output in outputs if abi in output]
        claimed.update(targets)
        install_outputs(cached, targets)
    unmatched = [output for output in outputs if output not in claimed]
    if unmatched:
        fail(f"{reg['name']}: outputs match no registered ABI: {unmatched}")


def emit_source_outputs(name, src_dir, emit):
    """Copy a git-source upstream's Kotlin sources and resources for Gradle.

    termlib ships as an AAR upstream; building it from source means the app
    compiles its Kotlin sources and merges its resources itself. The patched
    tree's java/ and res/ directories land under the gitignored dest so
    app/build.gradle.kts can point sourceSets.main at them.
    """
    dest = Path(emit["dest"])
    if dest.is_absolute() or ".." in dest.parts:
        fail(f"{name}: unsafe sources_out dest {emit['dest']!r}")
    target = ROOT / dest
    java_src = src_dir / emit["java"]
    res_src = src_dir / emit["res"] if "res" in emit else None
    for label, src in (("java", java_src), ("res", res_src)):
        if src is None:
            continue
        if not src.is_dir():
            fail(f"{name}: sources_out {label} path {src} is not a directory")
    if target.exists():
        try:
            shutil.rmtree(target)
        except OSError as error:
            fail(f"cannot clean {target}: {error}")
    shutil.copytree(java_src, target / "java")
    if res_src is not None:
        shutil.copytree(res_src, target / "res")
    # Upstream uses region-qualified or modern ISO codes (values-zh-rCN, values-id) while
    # the app packages values-zh and values-in and filters qualifiers via resourceConfigurations.
    for old_qual, new_qual in (("values-zh-rCN", "values-zh"), ("values-id", "values-in")):
        src_qual = target / "res" / old_qual
        dst_qual = target / "res" / new_qual
        if src_qual.is_dir() and not dst_qual.exists():
            src_qual.rename(dst_qual)
    kotlin = len(list((target / "java").rglob("*.kt")))
    java = len(list((target / "java").rglob("*.java")))
    resources = len(list((target / "res").rglob("*.xml"))) if res_src is not None else 0
    print(f"{name}: emitted {kotlin} Kotlin and {java} Java sources and {resources} resource files to {dest}")


def prepare_git_source(reg):
    """Download the pinned source tarball and cross-compile it with the NDK."""
    name = reg["name"]
    commit = reg.get("commit", "")
    expected = reg.get("tarball_sha256", "")
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail(f"{name}: 'commit' must be a full 40-hex SHA")
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        fail(f"{name}: 'tarball_sha256' must be a SHA256 hex digest")
    if name not in GIT_SOURCE_BUILD:
        fail(
            f"{name} is a git-source but has no build recipe in tools/upstream.py; "
            "add its layout when registering it"
        )
    if GIT_SOURCE_BUILD[name]["tool"] in GRADLE_TOOLS:
        prepare_gradle_source(reg)
        return
    # The NDK is checked before downloading so a missing toolchain fails fast.
    source_only = GIT_SOURCE_BUILD[name]["tool"] == "sources"
    if not source_only:
        ndk = find_ndk()
        clang = find_clang(ndk)
        clangxx = find_clangxx(ndk)
    repo = github_repo(reg["source"])
    tarball = download(
        codeload_tarball_url(repo, commit),
        CACHE_DIR / f"{name}-{commit[:12]}.tar.gz",
        expected,
    )
    src_dir = extract_git_source(tarball, ROOT / "build" / f"{name}-src")
    apply_patches(name, src_dir)
    spec = GIT_SOURCE_BUILD[name]
    if spec.get("sources_out"):
        emit_source_outputs(name, src_dir, spec["sources_out"])
    if source_only:
        if reg.get("outputs"):
            fail(f"{name}: a source-only upstream cannot declare outputs")
        print(f"{name} {reg.get('version', '')} ({commit[:12]}) sources emitted, nothing compiled")
        return
    binaries = build_git_source(src_dir, clang, clangxx, name, reg.get("version", ""))
    if spec.get("host_output"):
        build_host_shared(src_dir, spec, name)
    by_arch = {}
    for output in reg.get("outputs", []):
        by_arch.setdefault(output_arch(output), []).append(output)
    members = spec.get("members")
    for arch, arch_outputs in by_arch.items():
        if members is None:
            binary = binaries.get(arch)
            if binary is None:
                fail(f"{name}: output needs an {arch} build, but the recipe only "
                     f"builds {sorted(binaries)}")
            kind = spec.get("elf", "static")
            etype = check_elf_kind(binary, arch, kind)
            interp = "PT_INTERP" if kind == "pie" else "no PT_INTERP"
            print(f"ELF check: 64-bit {arch}, {etype}, {kind} ({interp})")
            install_outputs(binary, arch_outputs)
            continue
        for output in arch_outputs:
            member = members.get(Path(output).name)
            if member is None:
                fail(f"{name}: no build member registered for {output}")
            binary = src_dir / member["path"]
            if not binary.is_file():
                fail(f"expected build output {binary} was not produced")
            etype = check_elf_kind(binary, arch, member.get("elf", "static"))
            print(f"ELF check: 64-bit {arch}, {Path(output).name}: {etype}")
            data = binary.read_bytes()
            if member.get("rewrite_elf"):
                data, info = rewrite_elf(data, arch)
                print(
                    f"{Path(output).name}: ELF rewrite "
                    f"renamed={info['renamed']}, "
                    f"runpaths_cleared={info['runpaths_cleared']}, "
                    f"needed={[s.decode() for s in info['needed']]}, "
                    f"soname={[s.decode() for s in info['soname']]}, "
                    f"runpath={[s.decode() for s in info['runpath']]}"
                )
            install_output_bytes(data, output)
    print(f"{name} {reg.get('version', '')} ({commit[:12]}) installed from {ndk}")


# ---------------------------------------------------------------------------
# Termux plugin apps (Gradle)

GRADLE_TOOLS = ("gradle-library", "gradle-app")
LOAD_ALIGN = 16384  # 16 KB pages: Android 15 devices and the store rules need it
_MATERIALIZED = {}


def materialize_gradle_source(reg):
    """Unpack and patch the pinned source of [reg] into build/termux-addons/<name>-src.

    Returns the source root. Every registry is unpacked once per run; the library
    trees the plugin apps include are shared by all of them.
    """
    name = reg["name"]
    if name in _MATERIALIZED:
        return _MATERIALIZED[name]
    commit = reg.get("commit", "")
    expected = reg.get("tarball_sha256", "")
    if not re.fullmatch(r"[0-9a-f]{40}", commit):
        fail(f"{name}: 'commit' must be a full 40-hex SHA")
    if not re.fullmatch(r"[0-9a-f]{64}", expected):
        fail(f"{name}: 'tarball_sha256' must be a SHA256 hex digest")
    tarball = download(
        codeload_tarball_url(github_repo(reg["source"]), commit),
        CACHE_DIR / f"{name}-{commit[:12]}.tar.gz",
        expected,
    )
    root = ADDONS_DIR / f"{name}-src"
    staging = ADDONS_DIR / f".extract-{name}"
    top = extract_git_source(tarball, staging)
    if root.exists():
        try:
            shutil.rmtree(root)
        except OSError as error:
            fail(f"cannot clean {root}: {error}")
    shutil.move(str(top), str(root))
    shutil.rmtree(staging, ignore_errors=True)
    apply_patches(name, root)
    _MATERIALIZED[name] = root
    return root


def required_sdk_packages(src_dir, spec):
    """(platform directory name, build-tools version) the plugin app compiles with."""
    properties = (src_dir / "gradle.properties").read_text(encoding="utf-8")
    match = re.search(r"^compileSdkVersion\s*=\s*(\d+)\s*$", properties, re.MULTILINE)
    if not match:
        fail(f"{src_dir.name}: gradle.properties has no compileSdkVersion")
    return f"android-{match.group(1)}", spec["build_tools"]


def check_sdk_packages(sdk, platform, build_tools):
    """Fail with the sdkmanager command when a required SDK package is missing."""
    missing = []
    if not (sdk / "platforms" / platform).is_dir():
        missing.append(f"platforms;{platform}")
    if not (sdk / "build-tools" / build_tools).is_dir():
        missing.append(f"build-tools;{build_tools}")
    if missing:
        packages = " ".join(f'"{package}"' for package in missing)
        fail(f"Android SDK packages missing under {sdk}: {', '.join(missing)}. "
             f"Install them with sdkmanager {packages} and re-run")


def gradle_arguments(spec, lib_specs, ndk_version):
    """Gradle command line (after the wrapper) building the unsigned release APK."""
    arguments = ["assembleRelease", "--no-daemon", "--console=plain"]
    properties = {}
    for lib in lib_specs:
        properties.update(lib.get("gradle_properties", {}))
        if lib.get("ndk"):
            properties["ndkVersion"] = ndk_version
    for key in sorted(properties):
        arguments.append(f"-P{key}={properties[key]}")
    return arguments


def load_alignments(data):
    """p_align of every PT_LOAD segment of an ELF64 little-endian file."""
    if len(data) < 64 or data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
        fail("not an ELF64 little-endian file")
    fields = ELF_HEADER.unpack_from(data, 0)
    phoff, phentsize, phnum = fields[5], fields[9], fields[10]
    if phoff + phnum * phentsize > len(data):
        fail("program headers are truncated")
    aligns = []
    for index in range(phnum):
        entry = PROGRAM_HEADER.unpack_from(data, phoff + index * phentsize)
        if entry[0] == PT_LOAD:
            aligns.append(entry[7])
    return aligns


def check_apk_alignment(apk):
    """Every packaged .so needs 16 KB LOAD segments, and stored ones a 16 KB file offset."""
    problems = []
    with zipfile.ZipFile(apk) as archive:
        for info in archive.infolist():
            if not (info.filename.startswith("lib/") and info.filename.endswith(".so")):
                continue
            weak = [a for a in load_alignments(archive.read(info)) if a < LOAD_ALIGN]
            if weak:
                problems.append(f"{info.filename}: LOAD segment alignment {min(weak)} < {LOAD_ALIGN}")
            if info.compress_type == zipfile.ZIP_STORED:
                with open(apk, "rb") as raw:
                    raw.seek(info.header_offset + 26)
                    name_len, extra_len = struct.unpack("<HH", raw.read(4))
                data_offset = info.header_offset + 30 + name_len + extra_len
                if data_offset % LOAD_ALIGN:
                    problems.append(f"{info.filename}: stored at offset {data_offset}, not 16 KB aligned")
    if problems:
        fail(f"{Path(apk).name} is not 16 KB aligned:\n  " + "\n  ".join(problems))


def find_built_apk(src_dir, pattern):
    apks = sorted(src_dir.glob(pattern))
    if len(apks) != 1:
        fail(f"{src_dir.name}: expected exactly one APK matching {pattern}, found "
             f"{[apk.name for apk in apks]}")
    return apks[0]


def prepare_gradle_source(reg):
    """Unpack and patch a Termux plugin app (or library) and build the app's unsigned APK."""
    name = reg["name"]
    spec = GIT_SOURCE_BUILD[name]
    registries = {r["name"]: r for r in load_registries()}
    lib_specs = []
    for lib_name in spec.get("libs", []):
        if lib_name not in registries:
            fail(f"{name}: library {lib_name!r} is not registered")
        lib_specs.append(GIT_SOURCE_BUILD[lib_name])
    if spec["tool"] == "gradle-app":
        # Check the toolchain before downloading so a machine without the SDK fails fast.
        sdk = find_android_sdk()
        if any(lib.get("ndk") for lib in lib_specs):
            find_ndk()
    src_dir = materialize_gradle_source(reg)
    if spec["tool"] == "gradle-library":
        print(f"{name} {reg.get('version', '')} unpacked and patched in {src_dir}")
        return
    for lib_name in spec.get("libs", []):
        materialize_gradle_source(registries[lib_name])
    platform, build_tools = required_sdk_packages(src_dir, spec)
    check_sdk_packages(sdk, platform, build_tools)
    ndk_version = required_ndk_version()
    wrapper = ["gradlew.bat"] if os.name == "nt" else ["sh", "gradlew"]
    command = wrapper[:-1] + [str(src_dir / wrapper[-1])] + gradle_arguments(spec, lib_specs, ndk_version)
    env = os.environ.copy()
    env["ANDROID_HOME"] = str(sdk)
    log = ADDONS_DIR / f"{name}-gradle.log"
    print(f"{name}: building (log {log})")
    with open(log, "w", encoding="utf-8") as log_file:
        result = subprocess.run(command, cwd=src_dir, env=env, stdout=log_file,
                                stderr=subprocess.STDOUT)
    if result.returncode != 0:
        tail = log.read_text(encoding="utf-8", errors="replace").splitlines()[-30:]
        fail(f"{name}: Gradle failed (exit {result.returncode}); last lines of {log}:\n"
             + "\n".join(tail))
    apk = find_built_apk(src_dir, spec["apk"])
    check_apk_alignment(apk)
    print(f"{name}: 16 KB alignment ok")
    install_outputs(apk, reg.get("outputs", []))
    print(f"{name} {reg.get('version', '')} ({reg['commit'][:12]}) built, unsigned: {apk.name}")


def prepare_registries(registries):
    """Generate every registry's artifacts; one failure does not stop the rest."""
    failures = 0
    for reg in registries:
        try:
            if reg["kind"] == "termux-package":
                prepare_termux_package(reg)
            elif reg["kind"] == "release-asset":
                prepare_release_asset(reg)
            elif reg["kind"] == "git-source":
                prepare_git_source(reg)
            elif reg.get("outputs"):
                print(f"跳过 {reg['name']}（{reg['kind']}）：产物由对应构建脚本生成")
        except UpstreamError as error:
            failures += 1
            print(f"upstream: {reg['name']} 准备失败: {error}", file=sys.stderr)
    return failures


def is_plugin_build(reg):
    """A Termux plugin app or library: outside the APK and built by Gradle.

    A registry that is outside the APK for another reason (the Termux emulator source the
    parity tests read) still gets prepared, since the unit tests need it.
    """
    return not reg.get("shipped_in_app", True) and GIT_SOURCE_BUILD.get(reg["name"], {}).get("tool") in ("gradle-app", "gradle-library")


def select_for_prepare(registries, name, with_plugins):
    """What prepare builds: the named upstream, else everything the app ships.

    The Termux plugin apps (not shipped in the APK) are separate APKs that take minutes
    each and need more SDK packages, so a plain prepare leaves them to --plugins or a name.
    """
    if name:
        for reg in registries:
            if reg["name"] == name:
                return [reg]
        fail(f"unknown upstream {name!r}")
    return [reg for reg in registries if with_plugins or not is_plugin_build(reg)]




# Native programs written in this repository, with no upstream source: compiled with the NDK
# clang like the git-source recipes, into jniLibs where the app can execute them. "sources"
# are repo-relative, "output" the installed file, "elf" the shape check of check_elf_kind.
PROJECT_PROGRAMS = {
    # The root side of `su` in a Termux session (doc/runtime.md, "Runtime engine"); static so
    # that it runs under any su domain without depending on the app's libraries.
    "libztroot.so": {
        "arch": "aarch64",
        "sources": ["app/src/main/cpp/ztroot/*.c"],
        "output": "app/src/main/jniLibs/arm64-v8a/libztroot.so",
        "elf": "static",
    },
}


def prepare_project_programs():
    """Build [PROJECT_PROGRAMS]; returns how many failed (0 or 1: a missing NDK fails all)."""
    try:
        clang = find_clang(find_ndk())
        for name, spec in PROJECT_PROGRAMS.items():
            arch = spec["arch"]
            build_dir = ROOT / "build" / "project-programs" / arch
            build_dir.mkdir(parents=True, exist_ok=True)
            binary = build_dir / name
            sources = glob_sources(ROOT, name, spec["sources"])
            cmd = [
                str(clang),
                f"--target={ndk_target(arch)}",
                "-O2", "-DNDEBUG", "-Wall", "-Werror",
                "-fstack-protector-strong", "-fdata-sections", "-ffunction-sections",
                "-D_FILE_OFFSET_BITS=64",
                "-static",
                "-Wl,--gc-sections", "-Wl,--build-id=sha1",
                "-Wl,-z,noexecstack", "-Wl,--strip-all",
                "-Wl,-z,max-page-size=16384",
                "-o", str(binary),
                *(str(source) for source in sources),
            ]
            print(f"building {name} for {arch}: {clang} --target={ndk_target(arch)}")
            result = subprocess.run(cmd, cwd=ROOT)
            if result.returncode != 0:
                fail(f"clang exited with status {result.returncode} for {name}")
            etype = check_elf_kind(binary, arch, spec["elf"])
            print(f"ELF check: 64-bit {arch}, {name}: {etype}")
            install_output_bytes(binary.read_bytes(), spec["output"])
    except UpstreamError as error:
        print(f"upstream: 项目自带的原生程序准备失败: {error}", file=sys.stderr)
        return 1
    return 0


def cmd_prepare(args):
    registries = select_for_prepare(load_registries(), args.name, args.plugins)
    failures = prepare_registries(registries)
    if not args.name:
        failures += prepare_project_programs()
    return 1 if failures else 0


# ---------------------------------------------------------------------------
# update


def write_registry(reg):
    """Write [reg] back to upstream/<name>.json with stable formatting."""
    path = UPSTREAM_DIR / f"{reg['name']}.json"
    path.write_text(
        json.dumps(reg, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
    )


def drop_stale_archive(reg, previous):
    """A version change invalidates every archive URL: they name the old pin's files."""
    if previous != reg.get("version") and reg.pop("archive", None) is not None:
        print(
            f"{reg['name']}: 版本已变化，旧 archive 地址失效，已清除；"
            "新版本存档到发布页后按 doc/upstreams.md 补回"
        )


def update_termux_package(reg, version):
    repo = termux_repo(reg)
    target = version or check_latest_termux_version(reg, repo)
    files = {}
    for abi in reg.get("files", {}):
        stanza = packages_index(repo, abi).get(reg["name"])
        if stanza is None or stanza.get("Version") != target:
            fail(
                f"官方源没有 {reg['name']} {target} 的 {abi} 包；"
                "Termux 官方源只保留最新版，旧版本需要先存档"
            )
        filename = stanza.get("Filename")
        official_sha = stanza.get("SHA256")
        if not filename:
            fail(f"{reg['name']} {target} {abi}: Packages 索引缺少 Filename")
        if not official_sha:
            fail(f"{reg['name']} {target} {abi}: Packages 索引条目 {filename} 缺少 SHA256")
        url = f"{repo}/{filename}"
        deb_path = CACHE_DIR / Path(filename).name
        # The Packages index SHA256 is the official checksum; download() enforces it.
        download(url, deb_path, official_sha)
        files[abi] = {"url": url, "sha256": official_sha}
    previous = reg.get("version")
    reg["version"] = target
    reg["files"] = files
    drop_stale_archive(reg, previous)
    write_registry(reg)
    print(f"{reg['name']}: 已锁定 {target}，开始生成产物")
    prepare_termux_package(reg)


def check_latest_termux_version(reg, repo):
    versions = set()
    for abi in reg.get("files", {}):
        stanza = packages_index(repo, abi).get(reg["name"])
        if stanza is None:
            fail(f"官方源中没有 {reg['name']} 包")
        versions.add(stanza.get("Version", ""))
    if len(versions) != 1:
        fail(f"{reg['name']}: 各架构最新版本不一致: {sorted(versions)}")
    return versions.pop()


def update_release_asset(reg, tag):
    repo = github_repo(reg["source"])
    release = github_release(repo, tag)
    target_tag = release.get("tag_name", "")
    files = {}
    for abi in reg.get("files", {}):
        asset = find_release_asset(release.get("assets", []), abi)
        url = asset.get("browser_download_url")
        if not url:
            fail(f"{reg['name']}: asset {asset.get('name')} 没有下载地址")
        official = asset_sha256(asset)
        # The cache name is the release file name, the same one prepare_release_asset uses,
        # so the prepare that follows this update reuses the verified download.
        cache_name = Path(urllib.parse.urlparse(url).path).name
        download(url, CACHE_DIR / cache_name, official)
        files[abi] = {"url": url, "sha256": official}
    previous = reg.get("version")
    reg["version"] = target_tag
    reg["files"] = files
    drop_stale_archive(reg, previous)
    write_registry(reg)
    print(f"{reg['name']}: 已锁定 {target_tag}，开始生成产物")
    prepare_release_asset(reg)


def update_git_source(reg, ref, explicit_ref):
    repo = github_repo(reg["source"])
    if ref is None:
        meta = github_api(f"/repos/{repo}")
        branch = meta.get("default_branch")
        if not branch:
            fail(f"{reg['name']}: cannot determine the default branch of {repo}")
        ref = branch
    commit = github_api(f"/repos/{repo}/commits/{urllib.parse.quote(ref, safe='')}")
    sha = commit.get("sha", "")
    if not sha:
        fail(f"{reg['name']}: GitHub 未返回 {ref} 的提交")
    tarball_url = codeload_tarball_url(repo, sha)
    tarball_path = CACHE_DIR / f"{reg['name']}-{sha[:12]}.tar.gz"
    if sha == reg["commit"]:
        # Re-pinning the registered commit: its digest is the only reference.
        tarball = download(tarball_url, tarball_path, reg["tarball_sha256"])
    else:
        # codeload publishes no checksum for a new commit; the downloaded
        # digest becomes the new pin, so the cache is never reused here.
        tarball = fetch(tarball_url, tarball_path)
    actual = sha256_file(tarball)
    if explicit_ref:
        # --version named a ref (tag, branch or sha); record it as the version label.
        reg["version"] = ref
    reg["commit"] = sha
    reg["tarball_sha256"] = actual
    write_registry(reg)
    print(f"{reg['name']}: 已锁定 {sha[:12]}")
    if reg.get("outputs"):
        prepare_git_source(reg)


def cmd_update(args):
    reg = find_registry(args.name)
    version = args.version
    kind = reg["kind"]
    if kind == "termux-package":
        update_termux_package(reg, version)
    elif kind == "release-asset":
        update_release_asset(reg, version)
    elif kind == "git-source":
        update_git_source(reg, version, explicit_ref=version is not None)


# ---------------------------------------------------------------------------
# verify


def gradle_test_command(test_class):
    if os.name == "nt":
        return ["cmd", "/c", "gradlew.bat", "-q", ":app:testDebugUnitTest",
                "--tests", test_class]
    return ["./gradlew", "-q", ":app:testDebugUnitTest", "--tests", test_class]


def run_verify_item(item):
    """Run one verify entry; returns None when executed, else the pending text."""
    if item.startswith("unittest:"):
        test_class = item[len("unittest:"):].strip()
        if not test_class:
            return item
        command = gradle_test_command(test_class)
        print(f"  运行单元测试 {test_class}")
        result = subprocess.run(command, cwd=ROOT)
        if result.returncode != 0:
            fail(f"单元测试 {test_class} 失败（退出码 {result.returncode}）")
        return None
    if item.startswith("run:"):
        command = item[len("run:"):].strip()
        if not command:
            return item
        print(f"  运行 {command}")
        # Registry files are executable content: split into argv instead of a shell so
        # metacharacters in an entry cannot escape into the caller's environment.
        result = subprocess.run(shlex.split(command), cwd=ROOT)
        if result.returncode != 0:
            fail(f"命令失败（退出码 {result.returncode}）: {command}")
        return None
    return item


def cmd_verify(args):
    reg = find_registry(args.name)
    pending = []
    for raw in reg.get("verify", []):
        leftover = run_verify_item(str(raw))
        if leftover is not None:
            pending.append(leftover)
    if pending:
        print(f"{reg['name']} 待办（需人工或设备验证）：")
        for item in pending:
            print(f"  - {item}")


# ---------------------------------------------------------------------------
# source packages (corresponding source for release upload)


def source_archive_for(reg):
    """(url, sha256) of the upstream source archive matching the pinned inputs."""
    if reg["kind"] == "git-source":
        repo = github_repo(reg["source"])
        return codeload_tarball_url(repo, reg["commit"]), reg["tarball_sha256"]
    entry = reg.get("source_archive") or {}
    url = entry.get("url")
    sha = entry.get("sha256")
    if not url or not re.fullmatch(r"[0-9a-f]{64}", sha or ""):
        fail(f"{reg['name']}: 'source_archive' needs a url and a sha256")
    return url, sha


def extract_source_archive(archive_path, dest):
    """Extract a .zip or .tar.* into [dest]; returns the source root inside it."""
    with open(archive_path, "rb") as probe:
        zipped = probe.read(2) == b"PK"
    if zipped:
        with zipfile.ZipFile(archive_path) as archive:
            for member in archive.infolist():
                rel = safe_member_name(member.filename)
                target = dest.joinpath(*rel.split("/"))
                if member.is_dir():
                    target.mkdir(parents=True, exist_ok=True)
                else:
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(archive.read(member))
    else:
        with tarfile.open(archive_path, "r:*") as archive:
            members = archive.getmembers()
            for member in members:
                safe_member_name(member.name)
            for member in members:
                rel = safe_member_name(member.name)
                target = dest.joinpath(*rel.split("/"))
                if member.isdir():
                    target.mkdir(parents=True, exist_ok=True)
                elif member.isfile():
                    target.parent.mkdir(parents=True, exist_ok=True)
                    content = archive.extractfile(member)
                    if content is None:
                        fail(f"cannot read {member.name!r} from the source archive")
                    target.write_bytes(content.read())
    entries = [path for path in dest.iterdir()]
    if len(entries) == 1 and entries[0].is_dir():
        return entries[0]
    return dest


def source_readme(reg):
    """The README.txt explaining what a source package contains."""
    kind = reg["kind"]
    if kind == "termux-package":
        built = ("The Termux .deb packages listed in upstream/" + reg["name"] + ".json were "
                 "unpacked and their ELF entries rewritten by tools/upstream.py.")
    elif kind == "git-source":
        built = ("The sources were cross-compiled for Android with the NDK by "
                 "tools/upstream.py (see GIT_SOURCE_BUILD).")
    else:
        built = "The release assets listed in upstream/" + reg["name"] + ".json are shipped as-is."
    patches = ""
    if (PATCHES_DIR / reg["name"]).is_dir():
        patches = ("\n  zerotermux-next/patches/  this project's patches applied to the\n"
                   "                            upstream source before building")
    return f"""Corresponding source for {reg['name']} {reg.get('version', '')}, as distributed
by ZeroTermux-Next.

Layout:
  upstream/            {reg['name']} source, unmodified
  zerotermux-next/     this project's build scripts that turn it into the
                       shipped binaries (tools/upstream.py and this README){patches}
{built} The full process is documented in doc/upstreams.md of the project
repository: https://github.com/hanxinhao000/ZeroTermux-Next

License: {localized(reg, 'license', 'en') or reg.get('license', '')}
Upstream: {reg.get('source', '')}
"""


def package_version(reg):
    version = re.sub(r"[^A-Za-z0-9._-]+", "-", reg.get("version", "")).strip("-.")
    return version or "unknown"


def build_source_package(reg, out_dir):
    """Download the pinned upstream source and pack it with the build scripts."""
    name = reg["name"]
    url, sha = source_archive_for(reg)
    suffix = Path(urllib.parse.urlparse(url).path).suffix or ".bin"
    archive = download(url, CACHE_DIR / f"{name}-src{suffix}", sha)
    version = package_version(reg)
    prefix = f"{name}-{version}-src"
    with tempfile.TemporaryDirectory(prefix="source-pkg-", dir=ROOT / "build") as tmp:
        work = Path(tmp)
        extracted = work / "extracted"
        extracted.mkdir()
        src_root = extract_source_archive(archive, extracted)
        readme = work / "README.txt"
        readme.write_text(source_readme(reg), encoding="utf-8")
        scripts = work / "upstream.py"
        scripts.write_bytes((ROOT / "tools" / "upstream.py").read_bytes())
        target = out_dir / f"{prefix}.tar.gz"
        with tarfile.open(target, "w:gz") as tar:
            for path in sorted(src_root.rglob("*")):
                if path.is_file():
                    tar.add(path, arcname=f"{prefix}/upstream/{path.relative_to(src_root).as_posix()}",
                            recursive=False)
            tar.add(scripts, arcname=f"{prefix}/zerotermux-next/tools/upstream.py", recursive=False)
            tar.add(readme, arcname=f"{prefix}/zerotermux-next/README.txt", recursive=False)
            # Patches are part of the corresponding source: the shipped
            # binaries are built from upstream + these diffs.
            patch_dir = PATCHES_DIR / name
            if patch_dir.is_dir():
                for patch in sorted(patch_dir.glob("*.patch")):
                    tar.add(
                        patch,
                        arcname=f"{prefix}/zerotermux-next/patches/{patch.name}",
                        recursive=False,
                    )
            # This project's own sources compiled into the same library (its JNI glue).
            for pattern in GIT_SOURCE_BUILD.get(name, {}).get("project_sources", []):
                for path in sorted(ROOT.glob(pattern)):
                    tar.add(
                        path,
                        arcname=f"{prefix}/zerotermux-next/{path.relative_to(ROOT).as_posix()}",
                        recursive=False,
                    )
    print(f"{name}: {target}")
    return target


def cmd_source(args):
    registries = load_registries()
    if args.name:
        registries = [find_registry(args.name)]
    out_dir = Path(args.out)
    out_dir.mkdir(parents=True, exist_ok=True)
    failures = 0
    for reg in registries:
        try:
            build_source_package(reg, out_dir)
        except UpstreamError as error:
            failures += 1
            print(f"upstream: {reg['name']} 源码包失败: {error}", file=sys.stderr)
    return 1 if failures else 0


# ---------------------------------------------------------------------------


def main():
    # Output may be pasted into docs; keep it UTF-8 on every platform.
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(
        description="Register, check, update, prepare and verify upstream dependencies."
    )
    sub = parser.add_subparsers(dest="command", required=True)

    list_parser = sub.add_parser("list", help="list registered upstreams")
    list_parser.add_argument("--markdown", action="store_true",
                             help="output a markdown table for doc/upstreams.md "
                                  "or doc/upstreams.en.md")
    list_parser.add_argument("--lang", choices=("zh", "en"), default="zh",
                             help="language for purpose and notes text")
    list_parser.set_defaults(func=cmd_list)

    check_parser = sub.add_parser("check", help="query upstreams for newer versions")
    check_parser.add_argument("name", nargs="?", help="only check this upstream")
    check_parser.set_defaults(func=cmd_check)

    update_parser = sub.add_parser("update", help="pin a new version and regenerate")
    update_parser.add_argument("name", help="upstream name")
    update_parser.add_argument("--version", help="version, tag or ref to pin")
    update_parser.set_defaults(func=cmd_update)

    prepare_parser = sub.add_parser("prepare", help="regenerate build artifacts")
    prepare_parser.add_argument("name", nargs="?", help="only this upstream")
    prepare_parser.add_argument("--plugins", action="store_true",
                                help="also build the Termux plugin apps (separate APKs)")
    prepare_parser.set_defaults(func=cmd_prepare)

    verify_parser = sub.add_parser("verify", help="run locally runnable verifications")
    verify_parser.add_argument("name", help="upstream name")
    verify_parser.set_defaults(func=cmd_verify)

    source_parser = sub.add_parser(
        "source", help="pack upstream source and build scripts for release upload")
    source_parser.add_argument("name", nargs="?", help="only this upstream")
    source_parser.add_argument("--out", default=str(SOURCE_OUT_DIR),
                               help="output directory for the .tar.gz packages")
    source_parser.set_defaults(func=cmd_source)

    args = parser.parse_args()
    try:
        result = args.func(args)
    except UpstreamError as error:
        print(f"upstream: {error}", file=sys.stderr)
        return 1
    if result:
        return result
    return 0


if __name__ == "__main__":
    sys.exit(main())

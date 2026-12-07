#!/usr/bin/env python3
"""Register, check, update, prepare and verify upstream dependencies.

Every upstream the project builds on or downloads is registered in
upstream/<name>.json (see doc/upstreams.md for the format and the sync
flow). This script is the single entry point:

    list [--markdown]            list registered upstreams and pinned versions
    check [name]                 query each upstream for its latest version
    update <name> [--version V]  pin a new version, verify checksums, regenerate
    prepare                      regenerate all build artifacts from the registry
    verify <name>                run the locally runnable parts of its verify list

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
import struct
import subprocess
import sys
import tarfile
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
UPSTREAM_DIR = ROOT / "upstream"
CACHE_DIR = ROOT / "build" / "upstream-cache"
JNILIBS_DIR = ROOT / "app" / "src" / "main" / "jniLibs"

USER_AGENT = "zerotermux-next-upstream"
HTTP_TIMEOUT = 120

ARCH_TO_ABI = {"aarch64": "arm64-v8a", "x86_64": "x86_64"}
MACHINE = {"aarch64": 183, "x86_64": 62}  # EM_AARCH64, EM_X86_64

KINDS = ("termux-package", "release-asset", "git-source", "index")

# Deb package -> (path pattern below the Termux prefix inside data.tar, output name).
# The loader is a static ET_EXEC bootstrap without a dynamic section, so it is
# shipped byte for byte. A termux-package upstream without an entry here cannot
# be prepared; add its layout when registering it.
PACKAGE_LAYOUT = {
    "proot": [
        ("bin/proot", "libproot.so"),
        ("libexec/proot/loader", "libproot_loader.so"),
    ],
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
DT_NEEDED = 1
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29
DT_NULL = 0

INDEX_BASE_URL = "https://images.linuxcontainers.org/images"
INDEX_BUILD_NAME = re.compile(r"\d{8}_\d{2}:\d{2}")
INDEX_HREF = re.compile(r'href="([^"]*)"')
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


def download(url, dest, expected_sha256=None):
    """Download [url] to [dest] through a .part file, verifying [expected_sha256]."""
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    dest.parent.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and (expected_sha256 is None or sha256_file(dest) == expected_sha256):
        return dest
    part = dest.with_name(dest.name + ".part")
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
    actual = digest.hexdigest()
    if expected_sha256 is not None and actual != expected_sha256:
        part.unlink(missing_ok=True)
        fail(f"SHA256 mismatch for {url}: expected {expected_sha256}, got {actual}")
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


def cmd_list(args):
    registries = load_registries()
    if args.markdown:
        print("| 上游 | 类型 | 版本 | 用途 |")
        print("| --- | --- | --- | --- |")
        for reg in registries:
            print(
                f"| {reg['name']} | {reg['kind']} | {reg.get('version', '')} | "
                f"{reg.get('purpose', '')} |"
            )
        return
    for reg in registries:
        print(
            f"{reg['name']:<20} {reg['kind']:<16} {reg.get('version', ''):<42} "
            f"{reg.get('purpose', '')}"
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


def packages_index(repo, arch):
    """{package name: stanza fields} from the arch's Packages index."""
    key = (repo, arch)
    if key in _PACKAGES_CACHE:
        return _PACKAGES_CACHE[key]
    url = f"{repo}/dists/stable/main/binary-{arch}/Packages"
    text = http_get(url).decode("utf-8", errors="replace")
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
    digest = asset.get("digest") or ""
    if digest.startswith("sha256:"):
        return digest[len("sha256:"):]
    return None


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
            if official and official != pinned:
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
    return {sha}, [f"  {branch} 最新提交: {sha[:12]}"]


def decode_index_path(value):
    """%XX escapes in an href; build names are ASCII so bytes map to chars."""
    if "%" not in value:
        return value
    out = []
    i = 0
    while i < len(value):
        char = value[i]
        if char == "%" and i + 2 < len(value):
            try:
                out.append(chr(int(value[i + 1 : i + 3], 16)))
                i += 3
                continue
            except ValueError:
                pass
        out.append(char)
        i += 1
    return "".join(out)


def index_builds(html):
    """Build directory names (like 20261206_05:24) from an index page, newest last."""
    builds = []
    for match in INDEX_HREF.finditer(html):
        path = decode_index_path(match.group(1))
        if path.endswith("/"):
            name = path[:-1]
            if INDEX_BUILD_NAME.fullmatch(name):
                builds.append(name)
    return sorted(set(builds))


def check_index(reg):
    lines = []
    versions = set()
    base = (reg.get("homepage") or reg.get("source") or INDEX_BASE_URL).rstrip("/")
    if base.endswith("/images"):
        base = base[: -len("/images")]
    for directory in reg.get("directories", []):
        dist, release, label = (
            directory["distribution"],
            directory["release"],
            directory.get("name", directory["release"]),
        )
        per_arch = []
        for arch in reg.get("arches", []):
            url = f"{base}/images/{dist}/{release}/{arch}/default/"
            builds = index_builds(http_get(url).decode("utf-8", errors="replace"))
            latest = builds[-1] if builds else "无构建"
            per_arch.append(f"{arch} {latest}")
            if builds:
                versions.add(builds[-1])
        lines.append(f"  {label} ({dist}/{release}): " + ", ".join(per_arch))
    return versions, lines


def check_one(reg):
    kind = reg["kind"]
    if kind == "termux-package":
        return check_termux_package(reg)
    if kind == "release-asset":
        return check_release_asset(reg)
    if kind == "git-source":
        return check_git_source(reg)
    if kind == "index":
        return check_index(reg)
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
        if reg["kind"] == "index":
            verdict = "运行时取最新构建，无需锁定"
        elif reg["kind"] == "git-source":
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
        self.machine = fields[2]
        self.phoff = fields[5]
        self.phentsize = fields[9]
        self.phnum = fields[10]
        self.loads = []
        self.dynamic = None
        for index in range(self.phnum):
            entry = self.phoff + index * self.phentsize
            p_type, _, p_offset, p_vaddr, _, p_filesz, _, _ = PROGRAM_HEADER.unpack_from(
                data, entry
            )
            if p_type == PT_LOAD:
                self.loads.append((p_vaddr, p_offset, p_filesz))
            elif p_type == PT_DYNAMIC:
                self.dynamic = (p_offset, p_filesz)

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


def prepare_registries(registries):
    for reg in registries:
        if reg["kind"] == "termux-package":
            prepare_termux_package(reg)
        elif reg.get("outputs"):
            print(f"跳过 {reg['name']}（{reg['kind']}）：产物由对应构建脚本生成")


def cmd_prepare(args):
    prepare_registries(load_registries())


# ---------------------------------------------------------------------------
# update


def write_registry(reg):
    """Write [reg] back to upstream/<name>.json with stable formatting."""
    path = UPSTREAM_DIR / f"{reg['name']}.json"
    path.write_text(
        json.dumps(reg, indent=2, ensure_ascii=False) + "\n", encoding="utf-8"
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
        url = f"{repo}/{filename}"
        deb_path = CACHE_DIR / Path(filename).name
        # The Packages index SHA256 is the official checksum; download() enforces it.
        download(url, deb_path, official_sha)
        actual = sha256_file(deb_path)
        if official_sha and actual != official_sha:
            fail(f"{url}: sha256 {actual} 与官方索引 {official_sha} 不一致")
        files[abi] = {"url": url, "sha256": actual}
    reg["version"] = target
    reg["files"] = files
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
        suffix = posixpath.splitext(urllib.parse.urlparse(url).path)[1]
        cache_name = f"{reg['name']}-{target_tag}-{abi}{suffix}"
        path = download(url, CACHE_DIR / cache_name, official)
        actual = sha256_file(path)
        if official and actual != official:
            fail(f"{url}: sha256 {actual} 与 release digest {official} 不一致")
        files[abi] = {"url": url, "sha256": actual}
    reg["version"] = target_tag
    reg["files"] = files
    write_registry(reg)
    print(f"{reg['name']}: 已锁定 {target_tag}")
    if reg.get("outputs"):
        print(f"{reg['name']}: 该类上游的产物由对应构建步骤生成，请按 doc/upstreams.md 验证")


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
    tarball_url = f"https://codeload.github.com/{repo}/tar.gz/{sha}"
    tarball = download(tarball_url, CACHE_DIR / f"{reg['name']}-{sha[:12]}.tar.gz")
    actual = sha256_file(tarball)
    pinned_sha = reg.get("tarball_sha256")
    if sha == reg.get("commit") and pinned_sha and actual != pinned_sha:
        fail(
            f"{tarball_url}: sha256 {actual} 与登记的 {pinned_sha} 不一致，"
            "同一提交的源码包不应变化"
        )
    if explicit_ref:
        # --version named a ref (tag, branch or sha); record it as the version label.
        reg["version"] = ref
    reg["commit"] = sha
    reg["tarball_sha256"] = actual
    write_registry(reg)
    print(f"{reg['name']}: 已锁定 {sha[:12]}")
    if reg.get("outputs"):
        print(f"{reg['name']}: 该类上游的产物由对应构建脚本生成，请按 doc/upstreams.md 验证")


def update_index(reg, version):
    print(
        f"{reg['name']}: index 类上游的版本在运行时从目录页取最新构建，"
        "登记文件无需更新"
    )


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
    elif kind == "index":
        if version:
            fail("index 类上游不支持 --version")
        update_index(reg, version)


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
        result = subprocess.run(command, shell=True, cwd=ROOT)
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
                             help="output a markdown table for doc/upstreams.md")
    list_parser.set_defaults(func=cmd_list)

    check_parser = sub.add_parser("check", help="query upstreams for newer versions")
    check_parser.add_argument("name", nargs="?", help="only check this upstream")
    check_parser.set_defaults(func=cmd_check)

    update_parser = sub.add_parser("update", help="pin a new version and regenerate")
    update_parser.add_argument("name", help="upstream name")
    update_parser.add_argument("--version", help="version, tag or ref to pin")
    update_parser.set_defaults(func=cmd_update)

    sub.add_parser("prepare", help="regenerate all build artifacts").set_defaults(
        func=cmd_prepare
    )

    verify_parser = sub.add_parser("verify", help="run locally runnable verifications")
    verify_parser.add_argument("name", help="upstream name")
    verify_parser.set_defaults(func=cmd_verify)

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

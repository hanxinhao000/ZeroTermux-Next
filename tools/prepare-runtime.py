#!/usr/bin/env python3
"""Prepare the PRoot runtime as Android native libraries.

Downloads the Termux packages pinned in runtime/runtime-lock.json from the
official Termux repository, verifies their SHA256 digests, extracts the
binaries and rewrites their ELF dynamic entries so they work when loaded
from the app's native library directory. Downloaded packages are cached in
build/runtime-cache (git-ignored), so repeated runs do not need the network
as long as the cache is intact.
"""

import fnmatch
import hashlib
import io
import json
import posixpath
import struct
import sys
import tarfile
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOCK_FILE = ROOT / "runtime" / "runtime-lock.json"
CACHE_DIR = ROOT / "build" / "runtime-cache"
JNILIBS_DIR = ROOT / "app" / "src" / "main" / "jniLibs"

ARCH_TO_ABI = {"aarch64": "arm64-v8a", "x86_64": "x86_64"}
MACHINE = {"aarch64": 183, "x86_64": 62}  # EM_AARCH64, EM_X86_64

# Deb package -> (path pattern below the Termux prefix inside data.tar, output name).
# The loader is a static ET_EXEC bootstrap without a dynamic section, so it is
# shipped byte for byte.
PACKAGE_FILES = {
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


class PrepareError(Exception):
    pass


def fail(message):
    raise PrepareError(message)


def sha256_file(path):
    digest = hashlib.sha256()
    with open(path, "rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def fetch_package(url, dest, expected_sha256):
    """Return the cached .deb path, downloading it first if needed."""
    CACHE_DIR.mkdir(parents=True, exist_ok=True)
    if dest.is_file() and sha256_file(dest) == expected_sha256:
        return dest
    part = dest.with_name(dest.name + ".part")
    request = urllib.request.Request(
        url, headers={"User-Agent": "zerotermux-next-prepare-runtime"}
    )
    try:
        with urllib.request.urlopen(request, timeout=120) as response:
            part.write_bytes(response.read())
    except OSError as error:
        part.unlink(missing_ok=True)
        fail(f"download failed for {url}: {error}")
    digest = sha256_file(part)
    if digest != expected_sha256:
        part.unlink(missing_ok=True)
        fail(
            f"SHA256 mismatch for {url}: expected {expected_sha256}, got {digest}"
        )
    part.replace(dest)
    return dest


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


def main():
    lock = json.loads(LOCK_FILE.read_text(encoding="utf-8"))
    repo = lock["repo"].rstrip("/")
    for package, spec in lock["packages"].items():
        if package not in PACKAGE_FILES:
            fail(f"runtime-lock.json lists unknown package {package!r}")
        for arch, entry in spec["files"].items():
            if arch not in ARCH_TO_ABI:
                fail(f"unsupported architecture {arch!r}")
            abi = ARCH_TO_ABI[arch]
            url = f"{repo}/{entry['filename']}"
            deb_path = CACHE_DIR / Path(entry["filename"]).name
            fetch_package(url, deb_path, entry["sha256"])
            files = extract_prefix_files(deb_path)
            for pattern, output_name in PACKAGE_FILES[package]:
                rel = pick_member(files, pattern, deb_path.name)
                content = files[rel]
                content, info = rewrite_elf(content, arch)
                target = JNILIBS_DIR / abi / output_name
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(content)
                if info is None:
                    print(f"{abi}/{output_name}: {len(content)} bytes (static, unchanged)")
                else:
                    print(
                        f"{abi}/{output_name}: {len(content)} bytes, "
                        f"renamed={info['renamed']}, runpaths_cleared={info['runpaths_cleared']}, "
                        f"needed={[s.decode() for s in info['needed']]}, "
                        f"soname={[s.decode() for s in info['soname']]}, "
                        f"runpath={[s.decode() for s in info['runpath']]}"
                    )


if __name__ == "__main__":
    try:
        main()
    except PrepareError as error:
        print(f"prepare-runtime: {error}", file=sys.stderr)
        sys.exit(1)

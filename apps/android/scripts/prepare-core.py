#!/usr/bin/env python3
"""Prepare pinned NaïveProxy executables and the Android SOCKS5 tunnel."""

import hashlib
import struct
import subprocess
from io import BytesIO
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZipFile

TAG = "v154.0.8037.49-5"
RELEASE = f"https://github.com/klzgrad/naiveproxy/releases/download/{TAG}"
TUNNEL_TAG = "2.21.0"
TUNNEL_URL = f"https://github.com/heiher/hev-socks5-tunnel/releases/download/{TUNNEL_TAG}"
TUNNEL_SHA256 = "1bbdf035cf1185bcff63a3c8396b4949cff8cf385023d3f4d16dff786902ad34"
APP = Path(__file__).resolve().parents[1] / "app"
# ELF machine, GitHub release asset SHA-256, SHA-256 of the verified APK member.
CORES = {
    "arm64-v8a": (
        183,
        "3a532e6894d87c1fca5c527d3598892627829c76cb5b75ed831555f384841bd0",
        "23f950b4a813a63456070a7780001658da21e059b352f5a441ae8e66e5c97a74",
    ),
    "x86_64": (
        62,
        "af3e8070e882f0008b6511394ae4d3737ece508e9b34abee94cb2f59ddb5e940",
        "e9119426194f256607ed34a0e92abe2c06b7929129c17e36984d6ebfdb1467b4",
    ),
}


def download(url, expected):
    data = subprocess.check_output([
        "curl", "--disable", "-fsSL", "--proto", "=https", "--retry", "2",
        "--max-time", "180", url,
    ])
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError(f"SHA-256 mismatch for {url}")
    return data


def cached_file(path, expected):
    if path.is_file() and not path.is_symlink():
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() == expected:
            return data
    return None


def install(target, data, mode):
    target.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(dir=target.parent) as temp:
        staged = Path(temp) / target.name
        staged.write_bytes(data)
        staged.chmod(mode)
        staged.replace(target)


def verify_elf(data, machine, *, require_pie):
    ident, kind, arch, entry, phoff, size, count = struct.unpack_from("<16sHH4xQQ14xHH", data)
    if ident[:7] != b"\x7fELF\x02\x01\x01" or kind != 3 or arch != machine or size != 56:
        raise ValueError("Unexpected ELF format or ABI")
    executable = False
    interpreter = None
    for i in range(count):
        segment, flags, offset, addr, _, length, _, align = struct.unpack_from(
            "<IIQQQQQQ", data, phoff + i * size
        )
        if segment == 1:  # PT_LOAD
            if align < 16384 or (addr - offset) % 16384:
                raise ValueError("ELF load segment is not aligned for 16 KB pages")
            if flags & 1 and addr <= entry < addr + length:
                executable = True
        elif segment == 3:  # PT_INTERP
            interpreter = data[offset : offset + length]
    if require_pie and (not executable or interpreter != b"/system/bin/linker64\0"):
        raise ValueError("Expected an Android executable with a valid entry point")


def prepare_core(abi, machine, apk_hash, core_hash):
    # Despite its name, libnaive.so must be an Android PIE executable.
    target = APP / "src/main/jniLibs" / abi / "libnaive.so"
    cached = cached_file(target, core_hash)
    data = cached
    if data is None:
        name = f"naiveproxy-plugin-{TAG}-{abi}.apk"
        apk = download(f"{RELEASE}/{name}", apk_hash)
        with ZipFile(BytesIO(apk)) as archive:
            data = archive.read(f"lib/{abi}/libnaive.so")
        if hashlib.sha256(data).hexdigest() != core_hash:
            raise ValueError(f"SHA-256 mismatch for {abi}/libnaive.so")
    verify_elf(data, machine, require_pie=True)
    if cached is None:
        install(target, data, 0o755)
    else:
        target.chmod(0o755)
    print(f"Verified NaïveProxy {TAG}  {abi}  {core_hash}")


def prepare_tunnel():
    target = APP / "libs/hev-socks5-tunnel.aar"
    cached = cached_file(target, TUNNEL_SHA256)
    data = cached or download(f"{TUNNEL_URL}/{target.name}", TUNNEL_SHA256)
    with ZipFile(BytesIO(data)) as archive:
        for abi, (machine, _, _) in CORES.items():
            library = archive.read(f"jni/{abi}/libhev-socks5-tunnel.so")
            verify_elf(library, machine, require_pie=False)
    if cached is None:
        install(target, data, 0o644)
    print(f"Verified hev-socks5-tunnel {TUNNEL_TAG}  {TUNNEL_SHA256}")


if __name__ == "__main__":
    for abi, metadata in CORES.items():
        prepare_core(abi, *metadata)
    prepare_tunnel()

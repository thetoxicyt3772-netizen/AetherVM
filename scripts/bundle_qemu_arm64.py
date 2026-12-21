#!/usr/bin/env python3
"""
Downloads and packages real Android Bionic ARM64 qemu-system-aarch64 + EDK2/AAVMF
firmware from the official Termux APT repository into AetherVM's Android project:
  - app/src/main/jniLibs/arm64-v8a/libqemu_system_aarch64.so (+ recursive lib*.so deps)
  - app/src/main/assets/firmware/QEMU_EFI.fd
  - app/src/main/assets/firmware/QEMU_VARS.fd
  - app/src/main/assets/firmware/qemu_bundle_manifest.json

Why flatten .so.X -> .so and clear Termux RUNPATH?
  1. Android PackageManager ONLY extracts files matching `lib*.so` from jniLibs/arm64-v8a/
     into nativeLibraryDir (which carries SELinux exec permissions on Android 10-16).
  2. Termux binaries hardcode RUNPATH=/data/data/com.termux/files/usr/lib, which fails
     inside a standalone APK sandbox. Removing RUNPATH lets linker64 resolve siblings
     directly from LD_LIBRARY_PATH=$nativeLibDir.

Pure Python 3 stdlib (requires `dpkg-deb`, `patchelf`, and `readelf` on Linux CI runners).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import urllib.error
import urllib.request
from pathlib import Path

MIRRORS = [
    "https://packages.termux.dev/apt/termux-main",
    "https://grimler.se/termux/termux-main",
    "https://packages-cf.termux.dev/apt/termux-main",
]

ROOT_PACKAGES_BY_VARIANT = {
    "headless": ["qemu-system-aarch64-headless", "qemu-common"],
    "full": ["qemu-system-aarch64", "qemu-common"],
}

ROOT_PACKAGES_BY_ABI = {
    "arm64-v8a": {
        "headless": ["qemu-system-aarch64-headless", "qemu-common"],
        "full": ["qemu-system-aarch64", "qemu-common"],
    },
    "x86_64": {
        "headless": ["qemu-system-x86-64-headless", "qemu-system-aarch64-headless", "qemu-common"],
        "full": ["qemu-system-x86-64", "qemu-system-aarch64", "qemu-common"],
    },
}

TERMUX_ARCH_BY_ABI = {
    "arm64-v8a": "aarch64",
    "x86_64": "x86_64",
}

QEMU_BINARIES_BY_ABI = {
    "arm64-v8a": [
        ("bin/qemu-system-aarch64", "libqemu_system_aarch64.so"),
    ],
    "x86_64": [
        ("bin/qemu-system-x86_64", "libqemu_system_x86_64.so"),
        ("bin/qemu-system-aarch64", "libqemu_system_aarch64.so"),
    ],
}

X86_FIRMWARE_FILES = [
    "bios-256k.bin",
    "bios.bin",
    "kvmvapic.bin",
    "linuxboot_dma.bin",
    "vgabios.bin",
    "vgabios-stdvga.bin",
    "vgabios-virtio.bin",
    "vgabios-ramfb.bin",
]

# Fallback official Ubuntu/Debian EFI firmware package if Termux qemu-common omits .fd files.
DEBIAN_QEMU_EFI_FALLBACK_URLS = [
    "http://ports.ubuntu.com/pool/main/e/edk2/qemu-efi-aarch64_2024.02-2ubuntu0.4_all.deb",
    "http://ftp.debian.org/debian/pool/main/e/edk2/qemu-efi-aarch64_2022.11-6+deb12u2_all.deb",
]

# System libraries always provided by Android Bionic — never bundle them from Termux.
ANDROID_SYSTEM_LIBS = {
    "libc.so",
    "libm.so",
    "libdl.so",
    "liblog.so",
    "libandroid.so",
    "libz.so",
    "libEGL.so",
    "libGLESv1_CM.so",
    "libGLESv2.so",
    "libGLESv3.so",
    "libvulkan.so",
    "libaaudio.so",
    "libOpenSLES.so",
    "libmediandk.so",
    "libcamera2ndk.so",
    "libnativewindow.so",
    "libsync.so",
    "libc++_shared.so",
    "libjnigraphics.so",
    "libicu.so",
}

# Packages that are not needed when qemu-system-aarch64-headless runs via QMP + stdio.
SKIP_PACKAGES = {
    "termux-tools",
    "apt",
    "dpkg",
    "bash",
    "coreutils",
    "debianutils",
    "dash",
    "sh",
    "busybox",
    "ca-certificates",
    "resolv-conf",
    "openssl-tool",
    "alsa-plugins",
}

TERMUX_USR = "data/data/com.termux/files/usr"


def download_bytes(url: str, timeout: int = 60) -> bytes:
    req = urllib.request.Request(url, headers={"User-Agent": "AetherVM-CI-Bundler/0.2"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read()


def fetch_packages_index(termux_arch: str = "aarch64") -> tuple[str, dict[str, dict[str, str]]]:
    last_err: Exception | None = None
    for mirror in MIRRORS:
        index_url = f"{mirror}/dists/stable/main/binary-{termux_arch}/Packages"
        print(f"[bundle:{termux_arch}] Fetching Termux index: {index_url}")
        try:
            raw = download_bytes(index_url).decode("utf-8", errors="replace")
            return mirror, parse_packages_index(raw)
        except Exception as exc:
            print(f"[bundle:{termux_arch}] Mirror failed ({mirror}): {exc}", file=sys.stderr)
            last_err = exc
    raise RuntimeError(f"All Termux mirrors failed for {termux_arch}: {last_err}")


def parse_packages_index(text: str) -> dict[str, dict[str, str]]:
    packages: dict[str, dict[str, str]] = {}
    current: dict[str, str] = {}
    last_key: str | None = None

    for line in text.splitlines():
        if not line.strip():
            name = current.get("Package")
            if name:
                packages[name] = current
            current = {}
            last_key = None
            continue
        if line[0].isspace() and last_key:
            current[last_key] = current.get(last_key, "") + "\n" + line.strip()
        elif ":" in line:
            k, v = line.split(":", 1)
            last_key = k.strip()
            current[last_key] = v.strip()

    if current.get("Package"):
        packages[current["Package"]] = current
    return packages


def parse_depends(dep_field: str) -> list[str]:
    result: list[str] = []
    for entry in dep_field.split(","):
        first_alt = entry.split("|")[0].strip()
        if not first_alt:
            continue
        pkg_name = re.split(r"[\s(:]", first_alt, maxsplit=1)[0].strip()
        if pkg_name:
            result.append(pkg_name)
    return result


def resolve_closure(index: dict[str, dict[str, str]], roots: list[str]) -> list[str]:
    ordered: list[str] = []
    visited: set[str] = set()
    queue = list(roots)

    while queue:
        pkg = queue.pop(0)
        if pkg in visited or pkg in SKIP_PACKAGES:
            continue
        visited.add(pkg)
        meta = index.get(pkg)
        if not meta:
            print(f"[bundle] Warning: dependency '{pkg}' not found in index (may be virtual/base).")
            continue
        ordered.append(pkg)
        deps = parse_depends(meta.get("Depends", ""))
        for dep in deps:
            if dep not in visited and dep not in SKIP_PACKAGES:
                queue.append(dep)
    return ordered


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b""):
            h.update(chunk)
    return h.hexdigest()


def ensure_deb(mirror: str, meta: dict[str, str], cache_dir: Path) -> Path:
    rel = meta["Filename"]
    expected_sha = meta.get("SHA256", "").lower()
    dest = cache_dir / Path(rel).name
    if dest.exists() and expected_sha and sha256_file(dest) == expected_sha:
        return dest

    url = f"{mirror}/{rel}"
    print(f"[bundle] Downloading {meta['Package']} ({meta.get('Version', '?')}) -> {dest.name}")
    data = download_bytes(url, timeout=180)
    dest.write_bytes(data)

    if expected_sha:
        actual = sha256_file(dest)
        if actual != expected_sha:
            dest.unlink(missing_ok=True)
            raise RuntimeError(f"SHA256 mismatch for {dest.name}: expected {expected_sha}, got {actual}")
    return dest


def run_cmd(cmd: list[str], check: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(cmd, text=True, capture_output=True, check=check)


def get_needed_libs(elf_path: Path) -> list[str]:
    res = run_cmd(["readelf", "-d", str(elf_path)], check=False)
    needed: list[str] = []
    for line in res.stdout.splitlines():
        m = re.search(r"\(NEEDED\)\s+Shared library:\s+\[([^\]]+)\]", line)
        if m:
            needed.append(m.group(1))
    return needed


def is_elf_aarch64(elf_path: Path) -> bool:
    res = run_cmd(["readelf", "-h", str(elf_path)], check=False)
    return "ELF64" in res.stdout and "AArch64" in res.stdout


def min_load_align(elf_path: Path) -> int:
    res = run_cmd(["readelf", "-lW", str(elf_path)], check=False)
    aligns: list[int] = []
    for line in res.stdout.splitlines():
        stripped = line.strip()
        if stripped.startswith("LOAD "):
            parts = stripped.split()
            try:
                aligns.append(int(parts[-1], 16))
            except (ValueError, IndexError):
                pass
    return min(aligns) if aligns else 0


# ---- Pure-Python in-place ELF64 dynamic-section patcher & verifier (zero patchelf) ----
PT_LOAD = 1
PT_DYNAMIC = 2
DT_NULL = 0
DT_NEEDED = 1
DT_HASH = 4
DT_STRTAB = 5
DT_STRSZ = 10
DT_SONAME = 14
DT_RPATH = 15
DT_RUNPATH = 29
DT_GNU_HASH = 0x6FFFFEF5
EM_AARCH64 = 183
EM_X86_64 = 62
ALLOWED_MACHINES = {EM_AARCH64, EM_X86_64}
EXPECTED_MACHINE_BY_ABI = {
    "arm64-v8a": EM_AARCH64,
    "x86_64": EM_X86_64,
}


def _parse_elf64_headers(
    buf: bytes | bytearray,
    expected_machine: int | None = None,
) -> tuple[list[tuple[int, int, int, int, int]], tuple[int, int] | None]:
    """Returns (load_segments[(p_offset, p_vaddr, p_filesz, p_memsz, p_align)], (dyn_off, dyn_sz) | None)."""
    if len(buf) < 64 or buf[:4] != b"\x7fELF":
        raise RuntimeError("Not an ELF binary")
    if buf[4] != 2 or buf[5] != 1:
        raise RuntimeError("Expected ELF64 little-endian binary")
    e_machine = struct.unpack_from("<H", buf, 18)[0]
    if expected_machine is not None:
        if e_machine != expected_machine:
            raise RuntimeError(f"Expected ELF machine {expected_machine}, got {e_machine}")
    elif e_machine not in ALLOWED_MACHINES:
        raise RuntimeError(f"Expected EM_AARCH64 (183) or EM_X86_64 (62), got {e_machine}")
    e_phoff = struct.unpack_from("<Q", buf, 32)[0]
    e_phentsize, e_phnum = struct.unpack_from("<HH", buf, 54)

    loads: list[tuple[int, int, int, int, int]] = []
    dyn_seg: tuple[int, int] | None = None
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", buf, off
        )
        if p_type == PT_LOAD:
            loads.append((p_offset, p_vaddr, p_filesz, p_memsz, p_align))
        elif p_type == PT_DYNAMIC:
            dyn_seg = (p_offset, p_filesz)
    return loads, dyn_seg


def _va_to_file_offset(loads: list[tuple[int, int, int, int, int]], va: int) -> int | None:
    for p_offset, p_vaddr, p_filesz, _p_memsz, _p_align in loads:
        if p_vaddr <= va < p_vaddr + p_filesz:
            return p_offset + (va - p_vaddr)
    return None


def _read_cstr(buf: bytes | bytearray, start: int, end_limit: int) -> bytes:
    nul = buf.find(b"\x00", start, end_limit)
    if nul == -1:
        raise RuntimeError(f"Unterminated string in .dynstr at offset {start}")
    return bytes(buf[start:nul])


def patch_elf64_in_place(
    elf_path: Path,
    rename_map: dict[str, str],
    soname_override: str | None = None,
    expected_machine: int | None = None,
) -> dict[str, int]:
    """
    Safely patches an ELF64 (AArch64 or x86_64) binary strictly IN PLACE:
      - Neutralizes DT_RUNPATH / DT_RPATH by pointing d_val -> 0 (.dynstr[0] == NUL) without touching d_tag.
      - Renames DT_NEEDED / DT_SONAME strings in place inside .dynstr (requires len(new) <= len(old)).
      - Never shifts sections, never alters/appends PT_LOAD, never touches DT_HASH or DT_GNU_HASH.
    """
    buf = bytearray(elf_path.read_bytes())
    loads, dyn_seg = _parse_elf64_headers(buf, expected_machine=expected_machine)
    if dyn_seg is None:
        raise RuntimeError(f"Missing PT_DYNAMIC segment: {elf_path}")
    dyn_off, dyn_sz = dyn_seg

    strtab_va: int | None = None
    strtab_sz = 0
    dyn_entries: list[tuple[int, int, int]] = []
    for pos in range(dyn_off, dyn_off + dyn_sz, 16):
        d_tag, d_val = struct.unpack_from("<qQ", buf, pos)
        dyn_entries.append((pos, d_tag, d_val))
        if d_tag == DT_STRTAB:
            strtab_va = d_val
        elif d_tag == DT_STRSZ:
            strtab_sz = d_val
        elif d_tag == DT_NULL:
            break

    if strtab_va is None or strtab_sz <= 0:
        raise RuntimeError(f"Missing DT_STRTAB/DT_STRSZ: {elf_path}")
    strtab_off = _va_to_file_offset(loads, strtab_va)
    if strtab_off is None:
        raise RuntimeError(f"Could not map DT_STRTAB vaddr {hex(strtab_va)} in {elf_path}")
    strtab_end = strtab_off + strtab_sz
    if buf[strtab_off] != 0:
        raise RuntimeError(f"ELF spec violation: .dynstr[0] is non-zero in {elf_path}")

    stats = {"rpaths_neutralized": 0, "needed_renamed": 0, "soname_renamed": 0}
    # Map old_string_offset -> (old_bytes, new_bytes) so identical offsets aren't clobbered ambiguously.
    pending_writes: dict[int, tuple[bytes, bytes]] = {}

    for pos, d_tag, d_val in dyn_entries:
        if d_tag in (DT_RUNPATH, DT_RPATH):
            if d_val != 0:
                # Point d_val to .dynstr[0] (guaranteed NUL byte) — leaves d_tag intact so parsing continues.
                struct.pack_into("<Q", buf, pos + 8, 0)
                stats["rpaths_neutralized"] += 1
        elif d_tag in (DT_NEEDED, DT_SONAME):
            if d_val >= strtab_sz:
                raise RuntimeError(f"DT string offset out of bounds in {elf_path}: {d_val}")
            old_b = _read_cstr(buf, strtab_off + d_val, strtab_end)
            old_s = old_b.decode("utf-8", errors="strict")
            new_s = rename_map.get(old_s)
            if d_tag == DT_SONAME and new_s is None and soname_override and soname_override != old_s:
                new_s = soname_override
            if new_s is None or new_s == old_s:
                continue
            new_b = new_s.encode("utf-8")
            if len(new_b) > len(old_b):
                raise RuntimeError(
                    f"In-place rename overflow in {elf_path.name}: '{old_s}' ({len(old_b)}B) -> '{new_s}' ({len(new_b)}B)"
                )
            if d_val > 0 and buf[strtab_off + d_val - 1] != 0:
                raise RuntimeError(
                    f"Refusing to overwrite suffix-merged .dynstr entry '{old_s}' at {d_val} in {elf_path.name}"
                )
            pending_writes[d_val] = (old_b, new_b)
            if d_tag == DT_NEEDED:
                stats["needed_renamed"] += 1
            else:
                stats["soname_renamed"] += 1

    # Write renamed strings strictly inside their original .dynstr slots (padded with NUL).
    for d_val, (old_b, new_b) in pending_writes.items():
        slot_start = strtab_off + d_val
        buf[slot_start : slot_start + len(old_b)] = new_b + b"\x00" * (len(old_b) - len(new_b))

    elf_path.write_bytes(buf)
    return stats


def verify_elf_integrity_gate(
    elf_paths: list[Path],
    lib_dir: Path,
    expected_machine: int | None = None,
    label: str = "arm64-v8a",
) -> dict[str, object]:
    """
    Strict CI integrity gate run AFTER in-place patching. Fails if ANY bundled binary has:
      - PT_LOAD with (p_offset % p_align) != (p_vaddr % p_align),
      - PT_LOAD with p_align < 0x4000 (16 KB),
      - Missing both DT_HASH and DT_GNU_HASH,
      - Unresolved DT_NEEDED outside ANDROID_SYSTEM_LIBS and lib_dir,
      - Residual /data/data/com.termux in DT_RUNPATH/DT_RPATH.
    """
    misaligned_loads: list[str] = []
    sub16k_loads: list[str] = []
    missing_hash: list[str] = []
    unresolved_needed: list[str] = []
    dirty_rpaths: list[str] = []

    available_libs = {p.name for p in lib_dir.glob("*.so")} | ANDROID_SYSTEM_LIBS

    for elf_path in elf_paths:
        buf = elf_path.read_bytes()
        loads, dyn_seg = _parse_elf64_headers(buf, expected_machine=expected_machine)
        if dyn_seg is None:
            raise RuntimeError(f"Gate FAIL: missing PT_DYNAMIC in {elf_path.name}")

        for p_offset, p_vaddr, _p_filesz, _p_memsz, p_align in loads:
            if p_align < 0x4000:
                sub16k_loads.append(f"{elf_path.name}(align={hex(p_align)})")
            if p_align > 0 and (p_offset % p_align) != (p_vaddr % p_align):
                misaligned_loads.append(
                    f"{elf_path.name}(off={hex(p_offset)},va={hex(p_vaddr)},align={hex(p_align)})"
                )

        dyn_off, dyn_sz = dyn_seg
        has_hash = False
        has_gnu_hash = False
        strtab_va: int | None = None
        strtab_sz = 0
        entries: list[tuple[int, int]] = []

        for pos in range(dyn_off, dyn_off + dyn_sz, 16):
            d_tag, d_val = struct.unpack_from("<qQ", buf, pos)
            entries.append((d_tag, d_val))
            if d_tag == DT_HASH:
                has_hash = True
            elif d_tag == DT_GNU_HASH:
                has_gnu_hash = True
            elif d_tag == DT_STRTAB:
                strtab_va = d_val
            elif d_tag == DT_STRSZ:
                strtab_sz = d_val
            elif d_tag == DT_NULL:
                break

        if not (has_hash or has_gnu_hash):
            missing_hash.append(elf_path.name)

        if strtab_va is not None and strtab_sz > 0:
            strtab_off = _va_to_file_offset(loads, strtab_va)
            if strtab_off is not None:
                strtab_end = strtab_off + strtab_sz
                for d_tag, d_val in entries:
                    if d_tag == DT_NEEDED and d_val < strtab_sz:
                        dep = _read_cstr(buf, strtab_off + d_val, strtab_end).decode("utf-8", errors="replace")
                        if dep not in available_libs:
                            unresolved_needed.append(f"{dep} (needed by {elf_path.name})")
                    elif d_tag in (DT_RUNPATH, DT_RPATH) and d_val < strtab_sz:
                        rp = _read_cstr(buf, strtab_off + d_val, strtab_end).decode("utf-8", errors="replace")
                        if "/data/data/com.termux" in rp:
                            dirty_rpaths.append(f"{elf_path.name}({rp})")

    report = {
        "checked_count": len(elf_paths),
        "misaligned_loads": misaligned_loads,
        "sub16k_loads": sub16k_loads,
        "missing_hash": missing_hash,
        "unresolved_needed": sorted(set(unresolved_needed)),
        "dirty_rpaths": dirty_rpaths,
    }

    print(f"[gate:{label}] Checked {len(elf_paths)} bundled ELF64 binaries (e_machine={expected_machine or 'any'})")
    print(f"[gate:{label}] Misaligned PT_LOADs (offset % align != vaddr % align): {len(misaligned_loads)}")
    print(f"[gate:{label}] PT_LOAD align < 16 KB: {len(sub16k_loads)}")
    print(f"[gate:{label}] Missing DT_HASH/DT_GNU_HASH: {len(missing_hash)}")
    print(f"[gate:{label}] Dirty Termux DT_RUNPATH/DT_RPATH: {len(dirty_rpaths)}")
    print(f"[gate:{label}] Unresolved DT_NEEDED (missing_sonames): {report['unresolved_needed']}")

    if misaligned_loads or sub16k_loads or missing_hash or unresolved_needed or dirty_rpaths:
        raise RuntimeError(
            f"ELF integrity gate FAILED ({label}):\n"
            + json.dumps(report, indent=2)
        )
    print(f"[gate:{label}] Integrity gate: PASS")
    return report


def normalized_android_name(soname: str) -> str:
    """
    Converts versioned ELF names like `libglib-2.0.so.0.8000.0` or `libglib-2.0.so.0`
    into Android-extractable `libglib-2.0.so`. If stripping the version would collide
    with a distinct library, callers handle deduplication by keeping a suffix before `.so`.
    """
    if soname.endswith(".so"):
        return soname
    idx = soname.find(".so.")
    if idx != -1:
        base = soname[:idx]
        suffix = soname[idx + 4 :].replace(".", "_")
        if not base.startswith("lib"):
            base = f"lib{base}"
        return f"{base}.so" if suffix == "0" else f"{base}_{suffix}.so"
    base = soname if soname.startswith("lib") else f"lib{soname}"
    return f"{base}.so"


def resolve_symlink_target(start: Path, lib_root: Path) -> Path | None:
    cur = start
    for _ in range(16):
        if not cur.is_symlink():
            return cur if cur.is_file() else None
        raw = os.readlink(cur)
        nxt = Path(raw)
        if nxt.is_absolute():
            # Map Termux absolute symlink inside extracted root
            rel = str(nxt).lstrip("/")
            cur = lib_root.parents[len(TERMUX_USR.split("/"))] / rel
        else:
            cur = (cur.parent / nxt).resolve()
            # Keep lookups bounded inside extracted staging tree
        if not cur.exists():
            alt = lib_root / Path(raw).name
            if alt.exists():
                cur = alt
            else:
                return None
    return None


def bundle_abi(abi: str, args: argparse.Namespace) -> None:
    termux_arch = TERMUX_ARCH_BY_ABI[abi]
    expected_machine = EXPECTED_MACHINE_BY_ABI[abi]
    root_packages = ROOT_PACKAGES_BY_ABI[abi][args.package_variant]
    qemu_pkg_name = root_packages[0]
    mirror, index = fetch_packages_index(termux_arch)
    closure = resolve_closure(index, root_packages)
    print(f"[bundle:{abi}] Variant={args.package_variant} | Resolved {len(closure)} packages: {', '.join(closure)}")

    if args.dry_run:
        return

    abi_cache = args.cache_dir / termux_arch
    abi_cache.mkdir(parents=True, exist_ok=True)
    jni_out = args.repo_root / f"app/src/main/jniLibs/{abi}"
    fw_out = args.repo_root / "app/src/main/assets/firmware"
    fw_x86_out = args.repo_root / "app/src/main/assets/firmware_x86_64"
    jni_out.mkdir(parents=True, exist_ok=True)
    fw_out.mkdir(parents=True, exist_ok=True)
    if abi == "x86_64":
        fw_x86_out.mkdir(parents=True, exist_ok=True)
        for name in X86_FIRMWARE_FILES + ["OVMF_CODE.fd", "OVMF_VARS.fd", "qemu_bundle_manifest_x86_64.json"]:
            (fw_x86_out / name).unlink(missing_ok=True)
    else:
        for name in ("QEMU_EFI.fd", "QEMU_VARS.fd", "efi-virtio.rom", "qemu_bundle_manifest.json"):
            (fw_out / name).unlink(missing_ok=True)
        keymaps_out = fw_out / "keymaps"
        if keymaps_out.exists():
            shutil.rmtree(keymaps_out)

    # Clean previously bundled Termux artifacts for this ABI
    for existing in jni_out.glob("*.so"):
        existing.unlink()

    with tempfile.TemporaryDirectory(prefix=f"aethervm_qemu_{abi}_") as tmp_str:
        stage = Path(tmp_str)
        for pkg in closure:
            deb = ensure_deb(mirror, index[pkg], abi_cache)
            run_cmd(["dpkg-deb", "-x", str(deb), str(stage)])

        usr_root = stage / TERMUX_USR
        qemu_specs = QEMU_BINARIES_BY_ABI[abi]
        qemu_srcs: list[tuple[Path, str]] = []
        for rel_bin, android_bin in qemu_specs:
            src = usr_root / rel_bin
            if not src.exists():
                raise RuntimeError(f"Expected binary missing inside Termux {termux_arch} packages: {src}")
            qemu_srcs.append((src, android_bin))

        lib_dir = usr_root / "lib"
        if not lib_dir.is_dir():
            raise RuntimeError(f"Expected lib directory missing: {lib_dir}")

        # Walk transitive DT_NEEDED libraries starting from ALL qemu binaries for this ABI
        needed_to_source: dict[str, Path] = {}
        needed_to_android: dict[str, str] = {}
        used_android_names: set[str] = {android_name for _, android_name in qemu_srcs}

        def map_name(soname: str) -> str:
            if soname in needed_to_android:
                return needed_to_android[soname]
            candidate = normalized_android_name(soname)
            if candidate in used_android_names or candidate in ANDROID_SYSTEM_LIBS:
                clean = re.sub(r"[^A-Za-z0-9_]", "_", soname.replace(".so", ""))
                if not clean.startswith("lib"):
                    clean = f"lib{clean}"
                candidate = f"{clean}.so"
            if len(candidate.encode("utf-8")) > len(soname.encode("utf-8")) or candidate in used_android_names:
                digest = hashlib.sha1(soname.encode("utf-8")).hexdigest()[: max(2, len(soname) - 6)]
                candidate = f"lib{digest}.so"
                if len(candidate.encode("utf-8")) > len(soname.encode("utf-8")):
                    raise RuntimeError(f"Cannot safely shorten colliding soname '{soname}' in place.")
            used_android_names.add(candidate)
            needed_to_android[soname] = candidate
            return candidate

        queue: list[str] = []
        for q_src, _ in qemu_srcs:
            queue.extend(get_needed_libs(q_src))
        visited_sonames: set[str] = set()
        missing_sonames: list[str] = []

        while queue:
            soname = queue.pop(0)
            if soname in visited_sonames or soname in ANDROID_SYSTEM_LIBS:
                continue
            visited_sonames.add(soname)

            cand = lib_dir / soname
            real = resolve_symlink_target(cand, lib_dir) if cand.exists() or cand.is_symlink() else None
            if real is None:
                nested_matches = [p for p in lib_dir.rglob(soname) if p.is_file() or p.is_symlink()]
                for m in nested_matches:
                    resolved = resolve_symlink_target(m, lib_dir)
                    if resolved is not None:
                        real = resolved
                        break
            if real is None:
                missing_sonames.append(soname)
                continue

            needed_to_source[soname] = real
            map_name(soname)
            for child_dep in get_needed_libs(real):
                if child_dep not in visited_sonames and child_dep not in ANDROID_SYSTEM_LIBS:
                    queue.append(child_dep)

        if missing_sonames:
            print(f"[bundle:{abi}] Warning: unresolved DT_NEEDED (expected system or optional): {missing_sonames}")

        # Copy all qemu binaries + shared libraries into jniLibs/<abi>/
        copied_targets: list[tuple[Path, str | None]] = []
        qemu_dests: list[Path] = []
        for q_src, android_bin in qemu_srcs:
            q_dest = jni_out / android_bin
            shutil.copy2(q_src, q_dest)
            q_dest.chmod(0o755)
            copied_targets.append((q_dest, None))
            qemu_dests.append(q_dest)
        qemu_dest = qemu_dests[0]

        for soname, real_src in sorted(needed_to_source.items()):
            android_name = needed_to_android[soname]
            dest = jni_out / android_name
            shutil.copy2(real_src, dest)
            dest.chmod(0o644)
            copied_targets.append((dest, android_name))

        # Patch RUNPATH/RPATH, SONAME, and versioned DT_NEEDED strictly IN PLACE (no patchelf).
        total_rpaths_cleared = 0
        total_needed_renamed = 0
        total_soname_renamed = 0

        for elf_path, new_soname in copied_targets:
            pstats = patch_elf64_in_place(
                elf_path,
                needed_to_android,
                soname_override=new_soname,
                expected_machine=expected_machine,
            )
            total_rpaths_cleared += pstats["rpaths_neutralized"]
            total_needed_renamed += pstats["needed_renamed"]
            total_soname_renamed += pstats["soname_renamed"]

        print(
            f"[bundle:{abi}] In-place ELF patch complete: rpaths_neutralized={total_rpaths_cleared}, "
            f"needed_renamed={total_needed_renamed}, soname_renamed={total_soname_renamed}"
        )

        # Strict CI integrity gate (same checks for BOTH EM_AARCH64 and EM_X86_64)
        gate_report = verify_elf_integrity_gate(
            [p for p, _ in copied_targets],
            jni_out,
            expected_machine=expected_machine,
            label=abi,
        )
        align_16k = [p.name for p, _ in copied_targets]
        align_4k: list[str] = []

        # Locate EDK2 / AAVMF firmware images inside Termux qemu-common (or fallback)
        def find_efi_files(root: Path) -> tuple[Path | None, Path | None]:
            code_candidates = [
                root / "share/qemu/edk2-aarch64-code.fd",
                root / "share/AAVMF/AAVMF_CODE.fd",
                root / "share/qemu-efi-aarch64/QEMU_EFI.fd",
            ]
            vars_candidates = [
                root / "share/qemu/edk2-aarch64-vars.fd",
                root / "share/AAVMF/AAVMF_VARS.fd",
                root / "share/qemu/edk2-arm-vars.fd",
            ]
            code = next((p for p in code_candidates if p.exists()), None)
            if code is None and (root / "share").exists():
                found = list((root / "share").rglob("*aarch64*code*.fd")) + list(
                    (root / "share").rglob("QEMU_EFI.fd")
                ) + list((root / "share").rglob("AAVMF_CODE.fd"))
                code = found[0] if found else None
            vars_f = next((p for p in vars_candidates if p.exists()), None)
            if vars_f is None and (root / "share").exists():
                found_v = list((root / "share").rglob("*vars*.fd")) + list(
                    (root / "share").rglob("QEMU_VARS.fd")
                ) + list((root / "share").rglob("AAVMF_VARS.fd"))
                vars_f = found_v[0] if found_v else None
            return code, vars_f

        efi_code, efi_vars = find_efi_files(usr_root)
        edk2_source = "termux-qemu-common"
        if efi_code is None and abi == "arm64-v8a":
            print(f"[bundle:{abi}] Note: Termux qemu-common omitted EDK2 .fd; fetching official qemu-efi-aarch64 fallback…")
            efi_stage = stage / "efi_fallback"
            efi_stage.mkdir(parents=True, exist_ok=True)
            efi_deb = abi_cache / "qemu-efi-aarch64-fallback.deb"
            if not efi_deb.exists():
                last_efi_err: Exception | None = None
                for url in DEBIAN_QEMU_EFI_FALLBACK_URLS:
                    try:
                        print(f"[bundle:{abi}] Downloading EFI fallback: {url}")
                        efi_deb.write_bytes(download_bytes(url, timeout=120))
                        break
                    except Exception as exc:
                        print(f"[bundle:{abi}] EFI fallback URL failed ({url}): {exc}", file=sys.stderr)
                        last_efi_err = exc
                if not efi_deb.exists():
                    raise RuntimeError(f"Could not download fallback EDK2 firmware: {last_efi_err}")
            run_cmd(["dpkg-deb", "-x", str(efi_deb), str(efi_stage)])
            efi_code, efi_vars = find_efi_files(efi_stage / "usr")
            if efi_code is None:
                found_any = list(efi_stage.rglob("*.fd"))
                efi_code = found_any[0] if found_any else None
            edk2_source = "debian-ubuntu-qemu-efi-aarch64"

        # Copy shared ARM64 EDK2 + ROM + keymaps when bundling arm64-v8a or if missing
        need_shared_fw = (abi == "arm64-v8a") or not (fw_out / "QEMU_EFI.fd").exists()
        if need_shared_fw:
            if efi_code is None:
                raise RuntimeError("Could not locate EDK2 AArch64 code firmware (.fd).")
            shutil.copy2(efi_code, fw_out / "QEMU_EFI.fd")
            if efi_vars is not None:
                shutil.copy2(efi_vars, fw_out / "QEMU_VARS.fd")

        virtio_rom_src = usr_root / "share/qemu/efi-virtio.rom"
        if not virtio_rom_src.exists():
            raise RuntimeError(f"Required ROM missing inside Termux qemu-common: {virtio_rom_src}")
        if (abi == "arm64-v8a") or not (fw_out / "efi-virtio.rom").exists():
            shutil.copy2(virtio_rom_src, fw_out / "efi-virtio.rom")
        virtio_rom_bytes = (fw_out / "efi-virtio.rom").stat().st_size

        keymaps_out = fw_out / "keymaps"
        keymaps_src = usr_root / "share/qemu/keymaps"
        if not keymaps_src.is_dir():
            raise RuntimeError(f"Required keymaps directory missing inside Termux qemu-common: {keymaps_src}")
        if (abi == "arm64-v8a") or not (keymaps_out / "en-us").is_file():
            keymaps_out.mkdir(parents=True, exist_ok=True)
            keymap_count = 0
            for km in sorted(keymaps_src.iterdir()):
                if km.is_file():
                    shutil.copy2(km, keymaps_out / km.name)
                    keymap_count += 1
        else:
            keymap_count = sum(1 for km in keymaps_out.iterdir() if km.is_file())
        has_en_us = (keymaps_out / "en-us").is_file()
        if not has_en_us:
            raise RuntimeError("Required keymap 'en-us' missing after bundling keymaps/")
        print(f"[bundle:{abi}] Shared QEMU data assets: efi-virtio.rom={virtio_rom_bytes} B, keymaps={keymap_count} (en-us={has_en_us})")

        ovmf_code_bytes = 0
        ovmf_vars_bytes = 0
        seabios_count = 0
        if abi == "x86_64":
            share_qemu = usr_root / "share/qemu"
            ovmf_code_src = share_qemu / "edk2-x86_64-code.fd"
            ovmf_vars_src = share_qemu / "edk2-i386-vars.fd"
            if not ovmf_code_src.exists() or not ovmf_vars_src.exists():
                raise RuntimeError(f"Missing OVMF firmware pair in {share_qemu}")
            shutil.copy2(ovmf_code_src, fw_x86_out / "OVMF_CODE.fd")
            shutil.copy2(ovmf_vars_src, fw_x86_out / "OVMF_VARS.fd")
            ovmf_code_bytes = (fw_x86_out / "OVMF_CODE.fd").stat().st_size
            ovmf_vars_bytes = (fw_x86_out / "OVMF_VARS.fd").stat().st_size
            for fname in X86_FIRMWARE_FILES:
                fsrc = share_qemu / fname
                if fsrc.exists():
                    shutil.copy2(fsrc, fw_x86_out / fname)
                    seabios_count += 1
                else:
                    raise RuntimeError(f"Missing x86_64 BIOS/VGA ROM file in {share_qemu}: {fname}")
            print(
                f"[bundle:x86_64] Bundled OVMF (code={ovmf_code_bytes} B, vars={ovmf_vars_bytes} B) "
                f"+ {seabios_count} SeaBIOS/VGA ROM files into {fw_x86_out}"
            )

        # Honest static capability probe inside the primary bundled qemu binary
        bundled_names = {p.name.lower() for p, _ in copied_targets}
        has_virgl_lib = any("virgl" in name for name in bundled_names)
        qemu_strings_raw = run_cmd(["strings", str(qemu_dest)], check=False).stdout
        has_virgl_support = has_virgl_lib and ("virtio-gpu-gl-pci" in qemu_strings_raw)
        has_venus_support = has_virgl_support and ("venus" in qemu_strings_raw)
        has_virtio_sound = "virtio-sound-pci" in qemu_strings_raw

        edk2_version = f"{index.get('qemu-common', {}).get('Version', 'unknown')} ({edk2_source})"
        manifest = {
            "abi": abi,
            "mirror": mirror,
            "package_variant": args.package_variant,
            "qemu_package": qemu_pkg_name,
            "qemu_binaries": [b for _, b in qemu_specs],
            "qemu_version": index[qemu_pkg_name].get("Version", "unknown"),
            "edk2_version": edk2_version,
            "edk2_source": edk2_source,
            "bundled_so_count": len(copied_targets),
            "has_virgl_support": has_virgl_support,
            "has_venus_support": has_venus_support,
            "has_virtio_sound": has_virtio_sound,
            "audio_transport": "wav-fifo-to-aaudio",
            "display_transport": "rfb-unix-to-gles3",
            "efi_code_source": efi_code.name if efi_code else None,
            "efi_code_bytes": (fw_out / "QEMU_EFI.fd").stat().st_size if (fw_out / "QEMU_EFI.fd").exists() else 0,
            "efi_vars_source": efi_vars.name if efi_vars else None,
            "efi_vars_bytes": (fw_out / "QEMU_VARS.fd").stat().st_size if (fw_out / "QEMU_VARS.fd").exists() else 0,
            "ovmf_code_bytes": ovmf_code_bytes,
            "ovmf_vars_bytes": ovmf_vars_bytes,
            "seabios_rom_count": seabios_count,
            "efi_virtio_rom_bytes": virtio_rom_bytes,
            "keymaps_count": keymap_count,
            "has_en_us_keymap": has_en_us,
            "missing_sonames": gate_report["unresolved_needed"],
            "integrity_gate": "PASS",
            "misaligned_loads_count": len(gate_report["misaligned_loads"]),
            "missing_hash_count": len(gate_report["missing_hash"]),
            "dirty_rpaths_count": len(gate_report["dirty_rpaths"]),
            "elf_align_16kb_count": len(align_16k),
            "elf_align_4kb_count": len(align_4k),
            "elf_align_4kb_sample": align_4k[:12],
        }
        manifest_path = (
            fw_out / "qemu_bundle_manifest.json"
            if abi == "arm64-v8a"
            else fw_x86_out / "qemu_bundle_manifest_x86_64.json"
        )
        manifest_path.write_text(json.dumps(manifest, indent=2) + "\n")

        print(f"[bundle:{abi}] Bundled {len(copied_targets)} ELF64 binaries into {jni_out}")
        print(
            f"[bundle:{abi}] Capabilities: virgl={has_virgl_support}, venus={has_venus_support}, "
            f"virtio_sound={has_virtio_sound}"
        )
        print(f"[bundle:{abi}] ELF LOAD alignment: {len(align_16k)} x >=16KB, {len(align_4k)} x <16KB")


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parent.parent)
    parser.add_argument("--cache-dir", type=Path, default=Path(".cache/termux-debs"))
    parser.add_argument(
        "--package-variant",
        choices=sorted(ROOT_PACKAGES_BY_VARIANT.keys()),
        default="headless",
        help="Termux QEMU package variant ('headless' default avoids X11/GBM bloat; 'full' explores VirGL deps).",
    )
    parser.add_argument(
        "--abi",
        choices=["arm64-v8a", "x86_64", "all"],
        default="all",
        help="Target Android ABI(s) to bundle. No 32-bit ABIs (armeabi-v7a, x86).",
    )
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    for tool in ("dpkg-deb", "readelf"):
        if not args.dry_run and shutil.which(tool) is None:
            raise RuntimeError(f"Required tool '{tool}' not found on PATH.")

    target_abis = ["arm64-v8a", "x86_64"] if args.abi == "all" else [args.abi]
    for abi in target_abis:
        bundle_abi(abi, args)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

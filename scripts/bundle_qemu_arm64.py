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


def fetch_packages_index() -> tuple[str, dict[str, dict[str, str]]]:
    last_err: Exception | None = None
    for mirror in MIRRORS:
        index_url = f"{mirror}/dists/stable/main/binary-aarch64/Packages"
        print(f"[bundle] Fetching Termux index: {index_url}")
        try:
            raw = download_bytes(index_url).decode("utf-8", errors="replace")
            return mirror, parse_packages_index(raw)
        except Exception as exc:
            print(f"[bundle] Mirror failed ({mirror}): {exc}", file=sys.stderr)
            last_err = exc
    raise RuntimeError(f"All Termux mirrors failed: {last_err}")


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


def _parse_elf64_headers(buf: bytes | bytearray) -> tuple[list[tuple[int, int, int, int, int]], tuple[int, int] | None]:
    """Returns (load_segments[(p_offset, p_vaddr, p_filesz, p_memsz, p_align)], (dyn_off, dyn_sz) | None)."""
    if len(buf) < 64 or buf[:4] != b"\x7fELF":
        raise RuntimeError("Not an ELF binary")
    if buf[4] != 2 or buf[5] != 1:
        raise RuntimeError("Expected ELF64 little-endian binary")
    e_machine = struct.unpack_from("<H", buf, 18)[0]
    if e_machine != EM_AARCH64:
        raise RuntimeError(f"Expected EM_AARCH64 (183), got {e_machine}")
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


def patch_elf64_in_place(elf_path: Path, rename_map: dict[str, str], soname_override: str | None = None) -> dict[str, int]:
    """
    Safely patches an ELF64 AArch64 binary strictly IN PLACE:
      - Neutralizes DT_RUNPATH / DT_RPATH by pointing d_val -> 0 (.dynstr[0] == NUL) without touching d_tag.
      - Renames DT_NEEDED / DT_SONAME strings in place inside .dynstr (requires len(new) <= len(old)).
      - Never shifts sections, never alters/appends PT_LOAD, never touches DT_HASH or DT_GNU_HASH.
    """
    buf = bytearray(elf_path.read_bytes())
    loads, dyn_seg = _parse_elf64_headers(buf)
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


def verify_elf_integrity_gate(elf_paths: list[Path], lib_dir: Path) -> dict[str, object]:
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
        loads, dyn_seg = _parse_elf64_headers(buf)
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

    print(f"[gate] Checked {len(elf_paths)} bundled ELF64 AArch64 binaries")
    print(f"[gate] Misaligned PT_LOADs (offset % align != vaddr % align): {len(misaligned_loads)}")
    print(f"[gate] PT_LOAD align < 16 KB: {len(sub16k_loads)}")
    print(f"[gate] Missing DT_HASH/DT_GNU_HASH: {len(missing_hash)}")
    print(f"[gate] Dirty Termux DT_RUNPATH/DT_RPATH: {len(dirty_rpaths)}")
    print(f"[gate] Unresolved DT_NEEDED (missing_sonames): {report['unresolved_needed']}")

    if misaligned_loads or sub16k_loads or missing_hash or unresolved_needed or dirty_rpaths:
        raise RuntimeError(
            "ELF integrity gate FAILED:\n"
            + json.dumps(report, indent=2)
        )
    print("[gate] Integrity gate: PASS")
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
    parser.add_argument("--dry-run", action="store_true")
    args = parser.parse_args()

    for tool in ("dpkg-deb", "readelf"):
        if not args.dry_run and shutil.which(tool) is None:
            raise RuntimeError(f"Required tool '{tool}' not found on PATH.")

    root_packages = ROOT_PACKAGES_BY_VARIANT[args.package_variant]
    qemu_pkg_name = root_packages[0]
    mirror, index = fetch_packages_index()
    closure = resolve_closure(index, root_packages)
    print(f"[bundle] Variant={args.package_variant} | Resolved {len(closure)} packages: {', '.join(closure)}")

    if args.dry_run:
        return 0

    args.cache_dir.mkdir(parents=True, exist_ok=True)
    jni_out = args.repo_root / "app/src/main/jniLibs/arm64-v8a"
    fw_out = args.repo_root / "app/src/main/assets/firmware"
    jni_out.mkdir(parents=True, exist_ok=True)
    fw_out.mkdir(parents=True, exist_ok=True)

    # Clean previously bundled Termux artifacts while keeping any local files out of the way
    for existing in jni_out.glob("*.so"):
        existing.unlink()
    for name in ("QEMU_EFI.fd", "QEMU_VARS.fd", "efi-virtio.rom", "qemu_bundle_manifest.json"):
        (fw_out / name).unlink(missing_ok=True)
    keymaps_out = fw_out / "keymaps"
    if keymaps_out.exists():
        shutil.rmtree(keymaps_out)

    with tempfile.TemporaryDirectory(prefix="aethervm_qemu_") as tmp_str:
        stage = Path(tmp_str)
        for pkg in closure:
            deb = ensure_deb(mirror, index[pkg], args.cache_dir)
            run_cmd(["dpkg-deb", "-x", str(deb), str(stage)])

        usr_root = stage / TERMUX_USR
        qemu_src = usr_root / "bin/qemu-system-aarch64"
        if not qemu_src.exists():
            raise RuntimeError(f"Expected binary missing inside Termux packages: {qemu_src}")

        lib_dir = usr_root / "lib"
        if not lib_dir.is_dir():
            raise RuntimeError(f"Expected lib directory missing: {lib_dir}")

        # Walk ONLY transitive DT_NEEDED libraries starting from qemu-system-aarch64
        needed_to_source: dict[str, Path] = {}
        needed_to_android: dict[str, str] = {}
        used_android_names: set[str] = {"libqemu_system_aarch64.so"}

        def map_name(soname: str) -> str:
            if soname in needed_to_android:
                return needed_to_android[soname]
            candidate = normalized_android_name(soname)
            if candidate in used_android_names or candidate in ANDROID_SYSTEM_LIBS:
                # Preserve uniqueness without exceeding the original .dynstr slot length.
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

        queue = list(get_needed_libs(qemu_src))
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
                # Some Termux deps (e.g. libpulsecommon-*.so) live in subdirectories like lib/pulseaudio/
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
            print(f"[bundle] Warning: unresolved DT_NEEDED (expected system or optional): {missing_sonames}")

        # Copy qemu-system-aarch64 + all required shared libraries into jniLibs/arm64-v8a/
        qemu_dest = jni_out / "libqemu_system_aarch64.so"
        shutil.copy2(qemu_src, qemu_dest)
        qemu_dest.chmod(0o755)

        copied_targets: list[tuple[Path, str | None]] = [(qemu_dest, None)]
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
            pstats = patch_elf64_in_place(elf_path, needed_to_android, soname_override=new_soname)
            total_rpaths_cleared += pstats["rpaths_neutralized"]
            total_needed_renamed += pstats["needed_renamed"]
            total_soname_renamed += pstats["soname_renamed"]

        print(
            f"[bundle] In-place ELF patch complete: rpaths_neutralized={total_rpaths_cleared}, "
            f"needed_renamed={total_needed_renamed}, soname_renamed={total_soname_renamed}"
        )

        # Strict CI integrity gate (fails build on misalignment, <16KB align, missing hash, or missing DT_NEEDED)
        gate_report = verify_elf_integrity_gate([p for p, _ in copied_targets], jni_out)
        align_16k = [p.name for p, _ in copied_targets]
        align_4k = []

        # Locate EDK2 / AAVMF firmware images inside Termux qemu-common (or fallback to Debian/Ubuntu edk2)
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
        if efi_code is None:
            print("[bundle] Note: Termux qemu-common omitted EDK2 .fd; fetching official qemu-efi-aarch64 fallback…")
            efi_stage = stage / "efi_fallback"
            efi_stage.mkdir(parents=True, exist_ok=True)
            efi_deb = args.cache_dir / "qemu-efi-aarch64-fallback.deb"
            if not efi_deb.exists():
                last_efi_err: Exception | None = None
                for url in DEBIAN_QEMU_EFI_FALLBACK_URLS:
                    try:
                        print(f"[bundle] Downloading EFI fallback: {url}")
                        efi_deb.write_bytes(download_bytes(url, timeout=120))
                        break
                    except Exception as exc:
                        print(f"[bundle] EFI fallback URL failed ({url}): {exc}", file=sys.stderr)
                        last_efi_err = exc
                if not efi_deb.exists():
                    raise RuntimeError(f"Could not download fallback EDK2 firmware: {last_efi_err}")
            run_cmd(["dpkg-deb", "-x", str(efi_deb), str(efi_stage)])
            efi_code, efi_vars = find_efi_files(efi_stage / "usr")
            if efi_code is None:
                found_any = list(efi_stage.rglob("*.fd"))
                efi_code = found_any[0] if found_any else None
            edk2_source = "debian-ubuntu-qemu-efi-aarch64"

        if efi_code is None:
            raise RuntimeError("Could not locate EDK2 AArch64 code firmware (.fd) in Termux or fallback packages.")

        shutil.copy2(efi_code, fw_out / "QEMU_EFI.fd")
        if efi_vars is not None:
            shutil.copy2(efi_vars, fw_out / "QEMU_VARS.fd")

        # Bundle efi-virtio.rom and keymaps/ so QEMU -L <firmware_dir> resolves virtio-net-pci & -vnc
        virtio_rom_src = usr_root / "share/qemu/efi-virtio.rom"
        if not virtio_rom_src.exists():
            raise RuntimeError(f"Required ROM missing inside Termux qemu-common: {virtio_rom_src}")
        shutil.copy2(virtio_rom_src, fw_out / "efi-virtio.rom")
        virtio_rom_bytes = (fw_out / "efi-virtio.rom").stat().st_size

        keymaps_src = usr_root / "share/qemu/keymaps"
        if not keymaps_src.is_dir():
            raise RuntimeError(f"Required keymaps directory missing inside Termux qemu-common: {keymaps_src}")
        keymaps_out.mkdir(parents=True, exist_ok=True)
        keymap_count = 0
        for km in sorted(keymaps_src.iterdir()):
            if km.is_file():
                shutil.copy2(km, keymaps_out / km.name)
                keymap_count += 1
        has_en_us = (keymaps_out / "en-us").is_file()
        if not has_en_us:
            raise RuntimeError("Required keymap 'en-us' missing after bundling keymaps/")
        print(f"[bundle] Bundled QEMU data assets: efi-virtio.rom={virtio_rom_bytes} B, keymaps={keymap_count} (en-us={has_en_us})")

        # Honest static capability probe inside the bundled qemu-system-aarch64 binary
        bundled_names = {p.name.lower() for p, _ in copied_targets}
        has_virgl_lib = any("virgl" in name for name in bundled_names)
        qemu_strings_raw = run_cmd(["strings", str(qemu_dest)], check=False).stdout
        has_virgl_support = has_virgl_lib and ("virtio-gpu-gl-pci" in qemu_strings_raw)
        has_venus_support = has_virgl_support and ("venus" in qemu_strings_raw)
        has_virtio_sound = "virtio-sound-pci" in qemu_strings_raw

        edk2_version = (
            index["edk2-aarch64"].get("Version", "unknown")
            if "edk2-aarch64" in index
            else f"{index.get('qemu-common', {}).get('Version', 'unknown')} ({edk2_source})"
        )

        manifest = {
            "mirror": mirror,
            "package_variant": args.package_variant,
            "qemu_package": qemu_pkg_name,
            "qemu_version": index[qemu_pkg_name].get("Version", "unknown"),
            "edk2_version": edk2_version,
            "edk2_source": edk2_source,
            "bundled_so_count": len(copied_targets),
            "has_virgl_support": has_virgl_support,
            "has_venus_support": has_venus_support,
            "has_virtio_sound": has_virtio_sound,
            "audio_transport": "wav-fifo-to-aaudio",
            "display_transport": "rfb-unix-to-gles3",
            "efi_code_source": efi_code.name,
            "efi_code_bytes": (fw_out / "QEMU_EFI.fd").stat().st_size,
            "efi_vars_source": efi_vars.name if efi_vars else None,
            "efi_vars_bytes": (fw_out / "QEMU_VARS.fd").stat().st_size if efi_vars else 0,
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
        (fw_out / "qemu_bundle_manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")

        print(f"[bundle] Bundled {len(copied_targets)} ARM64 ELF binaries into {jni_out}")
        print(
            f"[bundle] Capabilities: virgl={has_virgl_support}, venus={has_venus_support}, "
            f"virtio_sound={has_virtio_sound}"
        )
        print(f"[bundle] Firmware: QEMU_EFI.fd={manifest['efi_code_bytes']} B, QEMU_VARS.fd={manifest['efi_vars_bytes']} B")
        print(f"[bundle] ELF LOAD alignment: {len(align_16k)} x >=16KB, {len(align_4k)} x <16KB")
        if align_4k:
            print(
                "[bundle] NOTE: Prebuilt Termux libraries with <16KB LOAD alignment work via "
                "useLegacyPackaging=true on 4KB kernels, but may require 16KB-rebuilt libs on Android 15+ 16KB-page kernels."
            )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())

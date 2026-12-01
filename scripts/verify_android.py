"""Verify the installable ARM64 Android APK (signature, 16 KB ELF alignment, SDK bounds, manifest cleartext security, ABI, and path privacy)."""
from __future__ import annotations

import argparse
import os
from pathlib import Path
import re
import struct
import subprocess
import sys
from typing import Callable
import zipfile

from verify_native_privacy import verify_native_binary

ELF_MAGIC = b"\x7fELF"
ELFCLASS64 = 2
ELFDATA2LSB = 1
EM_AARCH64 = 183
PT_LOAD = 1
PAGE_ALIGNMENT_16K = 0x4000


def run_tool(*args: str | Path) -> str:
    return subprocess.check_output([str(a) for a in args], text=True, stderr=subprocess.STDOUT)


def parse_elf64_aarch64_load_alignments(data: bytes) -> list[int]:
    if len(data) < 64 or data[:4] != ELF_MAGIC:
        raise ValueError("invalid ELF64 header")
    if data[4] != ELFCLASS64 or data[5] != ELFDATA2LSB:
        raise ValueError("expected 64-bit little-endian ELF")

    (
        _e_type,
        e_machine,
        _e_version,
        _e_entry,
        e_phoff,
        _e_shoff,
        _e_flags,
        _e_ehsize,
        e_phentsize,
        e_phnum,
        _e_shentsize,
        _e_shnum,
        _e_shstrndx,
    ) = struct.unpack_from("<HHIQQQIHHHHHH", data, 16)

    if e_machine != EM_AARCH64:
        raise ValueError(f"expected EM_AARCH64 (183), got {e_machine}")
    if e_phentsize < 56 or e_phnum == 0:
        raise ValueError("missing ELF64 program headers")

    alignments: list[int] = []
    for idx in range(e_phnum):
        offset = e_phoff + idx * e_phentsize
        if offset + 56 > len(data):
            raise ValueError("truncated ELF64 program header table")
        p_type, _p_flags, _p_offset, _p_vaddr, _p_paddr, _p_filesz, _p_memsz, p_align = struct.unpack_from(
            "<IIQQQQQQ", data, offset
        )
        if p_type == PT_LOAD:
            alignments.append(p_align)
    if not alignments:
        raise ValueError("ELF64 contains no PT_LOAD segments")
    return alignments


def verify_merged_manifest_xmltree(xmltree_text: str) -> str:
    match = re.search(r"networkSecurityConfig(?:\([^)]*\))?=@(0x[0-9a-fA-F]+)", xmltree_text)
    if not match:
        if "networkSecurityConfig" not in xmltree_text:
            raise ValueError("merged AndroidManifest.xml missing android:networkSecurityConfig")
        raise ValueError("merged AndroidManifest.xml missing resolvable android:networkSecurityConfig resource id")
    res_id = match.group(1).lower()
    if re.search(r"usesCleartextTraffic.*=\(type 0x12\)0xffffffff", xmltree_text):
        raise ValueError("merged AndroidManifest.xml must not set usesCleartextTraffic=true")
    if re.search(r"usesCleartextTraffic(?:\([^)]*\))?=true\b", xmltree_text):
        raise ValueError("merged AndroidManifest.xml must not set usesCleartextTraffic=true")
    return res_id


def _parse_xmltree_bool(raw_value: str) -> bool | None:
    val = raw_value.strip().lower()
    if val == "true" or val.endswith("0xffffffff") or val.endswith("0x1"):
        return True
    if val == "false" or val.endswith("0x0"):
        return False
    return None


def resolve_network_security_config_paths(
    apk_path: Path,
    manifest_res_id: str | None,
    resources_text: str | None = None,
) -> list[str]:
    if not manifest_res_id:
        raise ValueError("merged AndroidManifest.xml missing resolvable android:networkSecurityConfig resource id")
    if not resources_text:
        raise ValueError("missing aapt2 resources dump required to resolve android:networkSecurityConfig")
    with zipfile.ZipFile(apk_path) as package:
        names = set(package.namelist())

    lines = resources_text.splitlines()
    blocks_by_id: dict[str, list[str]] = {}
    package_by_id: dict[str, str] = {}
    id_by_qualified_name: dict[str, str] = {}
    ids_by_short_name: dict[str, list[str]] = {}
    current_id: str | None = None
    current_package: str | None = None
    package_header_re = re.compile(r"^package\s+name=([^\s]+)", re.IGNORECASE)
    resource_header_re = re.compile(r"^resource\s+(0x[0-9a-fA-F]+)(?:\s+([^\s]+))?")

    for line in lines:
        stripped = line.strip()
        if not stripped:
            continue
        lowered = stripped.lower()
        pkg_match = package_header_re.match(stripped)
        if pkg_match:
            current_package = pkg_match.group(1).lower()
            current_id = None
            continue
        if lowered.startswith(("type ", "package ", "binary apk")):
            current_id = None
            continue
        header_match = resource_header_re.match(stripped)
        if header_match:
            current_id = header_match.group(1).lower()
            blocks_by_id.setdefault(current_id, [])
            if current_package:
                package_by_id[current_id] = current_package
            sym_name = header_match.group(2)
            if sym_name:
                sym_lower = sym_name.lower()
                if ":" in sym_lower:
                    pkg_part, short_part = sym_lower.split(":", 1)
                    id_by_qualified_name[sym_lower] = current_id
                    if current_id not in package_by_id:
                        package_by_id[current_id] = pkg_part
                    ids_by_short_name.setdefault(short_part, [])
                    if current_id not in ids_by_short_name[short_part]:
                        ids_by_short_name[short_part].append(current_id)
                else:
                    if current_package:
                        id_by_qualified_name[f"{current_package}:{sym_lower}"] = current_id
                    ids_by_short_name.setdefault(sym_lower, [])
                    if current_id not in ids_by_short_name[sym_lower]:
                        ids_by_short_name[sym_lower].append(current_id)
            continue
        if current_id is not None:
            blocks_by_id[current_id].append(stripped)

    resolved: list[str] = []
    visiting: set[str] = set()
    visited: set[str] = set()

    def resolve_symbolic_target(sym_target: str, owner_id: str) -> str | None:
        if ":" in sym_target:
            return id_by_qualified_name.get(sym_target)
        owner_pkg = package_by_id.get(owner_id)
        if owner_pkg:
            scoped = id_by_qualified_name.get(f"{owner_pkg}:{sym_target}")
            if scoped:
                return scoped
        candidates = ids_by_short_name.get(sym_target, [])
        if len(candidates) == 1:
            return candidates[0]
        return None

    def resolve_id(res_id: str) -> None:
        normalized = res_id.lower()
        if normalized in visiting:
            raise ValueError(
                f"cyclic android:networkSecurityConfig resource alias involving {normalized}"
            )
        if normalized in visited:
            return
        entries = blocks_by_id.get(normalized)
        if entries is None:
            raise ValueError(
                f"failed to resolve android:networkSecurityConfig resource {normalized} in APK resource table"
            )
        visiting.add(normalized)
        for entry in entries:
            file_match = re.search(r"\(file\)\s+([^\s]+)", entry)
            if file_match:
                candidate = file_match.group(1)
                if candidate not in names:
                    raise ValueError(
                        f"android:networkSecurityConfig resource {normalized} points to missing APK entry {candidate}"
                    )
                if candidate not in resolved:
                    resolved.append(candidate)
                continue
            hex_alias_match = re.search(r"@(0x[0-9a-fA-F]+)\b", entry)
            if hex_alias_match:
                resolve_id(hex_alias_match.group(1))
                continue
            sym_alias_match = re.search(r"@((?:[a-zA-Z0-9_.-]+:)?[a-zA-Z0-9_.-]+/[a-zA-Z0-9_.$]+)", entry)
            if sym_alias_match:
                sym_target = sym_alias_match.group(1).lower()
                target_id = resolve_symbolic_target(sym_target, normalized)
                if not target_id:
                    raise ValueError(
                        f"failed to resolve android:networkSecurityConfig alias @{sym_target} from {normalized}"
                    )
                resolve_id(target_id)
                continue
            raise ValueError(
                f"unsupported android:networkSecurityConfig resource entry for {normalized}: {entry!r}"
            )
        visiting.remove(normalized)
        visited.add(normalized)

    resolve_id(manifest_res_id)
    if not resolved:
        raise ValueError(
            f"failed to resolve android:networkSecurityConfig resource {manifest_res_id} in APK resource table"
        )
    return resolved


def resolve_network_security_config_path(
    apk_path: Path,
    manifest_res_id: str | None,
    resources_text: str | None = None,
) -> str:
    return resolve_network_security_config_paths(apk_path, manifest_res_id, resources_text)[0]


def verify_network_security_config_xmltree(nsc_xmltree: str) -> None:
    """Verify packaged network_security_config.xml denies cleartext globally and only exempts 127.0.0.1."""
    stack: list[tuple[int, str, dict[str, str]]] = []
    saw_root = False
    base_config_count = 0
    base_config_cleartext: bool | None = None
    cleartext_domains: list[tuple[str, bool | None]] = []
    domain_config_cleartext_stack: list[bool] = []
    current_domain_include_subdomains: bool | None = None
    in_domain_element = False
    saw_domain_text_in_current = False

    def current_domain_allows_cleartext() -> bool:
        return bool(domain_config_cleartext_stack and domain_config_cleartext_stack[-1])

    def close_element(tag: str) -> None:
        nonlocal in_domain_element, current_domain_include_subdomains, saw_domain_text_in_current
        if tag == "domain" and in_domain_element:
            if current_domain_allows_cleartext() and not saw_domain_text_in_current:
                raise ValueError("network_security_config cleartext <domain> element is empty")
            in_domain_element = False
            current_domain_include_subdomains = None
            saw_domain_text_in_current = False
        elif tag == "domain-config" and domain_config_cleartext_stack:
            domain_config_cleartext_stack.pop()

    for raw_line in nsc_xmltree.splitlines():
        if not raw_line.strip():
            continue
        indent = len(raw_line) - len(raw_line.lstrip(" "))
        stripped = raw_line.strip()

        if stripped.startswith("E:"):
            while stack and stack[-1][0] >= indent:
                _, closed_tag, _ = stack.pop()
                close_element(closed_tag)
            tag_match = re.match(r"E:\s*([^\s(]+)", stripped)
            if not tag_match:
                continue
            tag = tag_match.group(1).split(":")[-1]
            stack.append((indent, tag, {}))
            if tag == "network-security-config":
                saw_root = True
            elif tag == "base-config":
                base_config_count += 1
                if base_config_count > 1:
                    raise ValueError("network_security_config must not contain multiple <base-config> elements")
            elif tag == "debug-overrides":
                raise ValueError("network_security_config must not contain <debug-overrides>")
            elif tag == "domain-config":
                inherited = domain_config_cleartext_stack[-1] if domain_config_cleartext_stack else False
                domain_config_cleartext_stack.append(inherited)
            elif tag == "domain":
                in_domain_element = True
                current_domain_include_subdomains = None
                saw_domain_text_in_current = False
        elif stripped.startswith("A:") and stack:
            attr_match = re.match(r"A:\s*([^=(]+)(?:\([^)]*\))?=(.+)$", stripped)
            if not attr_match:
                continue
            attr_name = attr_match.group(1).strip().split(":")[-1]
            attr_val = attr_match.group(2).strip()
            cur_tag = stack[-1][1]
            stack[-1][2][attr_name] = attr_val
            if cur_tag == "base-config" and attr_name == "cleartextTrafficPermitted":
                parsed_bool = _parse_xmltree_bool(attr_val)
                if parsed_bool is None:
                    raise ValueError(f"unparseable base-config cleartextTrafficPermitted={attr_val!r}")
                if parsed_bool:
                    raise ValueError("network_security_config must explicitly set <base-config cleartextTrafficPermitted=\"false\">")
                base_config_cleartext = parsed_bool
            elif cur_tag == "domain-config" and attr_name == "cleartextTrafficPermitted":
                parsed_bool = _parse_xmltree_bool(attr_val)
                if parsed_bool is None:
                    raise ValueError(f"unparseable domain-config cleartextTrafficPermitted={attr_val!r}")
                if domain_config_cleartext_stack:
                    domain_config_cleartext_stack[-1] = parsed_bool
            elif cur_tag == "domain" and attr_name == "includeSubdomains":
                parsed_bool = _parse_xmltree_bool(attr_val)
                if parsed_bool is None:
                    raise ValueError(f"unparseable domain includeSubdomains={attr_val!r}")
                current_domain_include_subdomains = parsed_bool
        elif stripped.startswith("T:") and in_domain_element:
            text_match = re.match(r"T:\s*'([^']*)'", stripped)
            if not text_match:
                text_match = re.match(r'T:\s*"([^"]*)"', stripped)
            if text_match:
                domain_text = text_match.group(1).strip()
                saw_domain_text_in_current = True
                if current_domain_allows_cleartext():
                    cleartext_domains.append((domain_text, current_domain_include_subdomains))

    while stack:
        _, closed_tag, _ = stack.pop()
        close_element(closed_tag)

    if not saw_root:
        raise ValueError("network_security_config XML missing <network-security-config> root")
    if base_config_cleartext is not False:
        raise ValueError("network_security_config must explicitly set <base-config cleartextTrafficPermitted=\"false\">")
    if not cleartext_domains:
        raise ValueError("network_security_config must explicitly allow loopback 127.0.0.1 only")
    for domain_host, include_subdomains in cleartext_domains:
        if domain_host != "127.0.0.1":
            raise ValueError(f"network_security_config must only allow cleartext for 127.0.0.1, found {domain_host!r}")
        if include_subdomains is True:
            raise ValueError("network_security_config 127.0.0.1 exemption must set includeSubdomains=\"false\"")


def verify_apk_archive_and_manifest(
    apk_path: Path,
    badging_text: str,
    xmltree_text: str | None = None,
    *,
    nsc_xmltree_text: str | None = None,
    check_dex_privacy: bool = True,
) -> int:
    if not re.search(r"^(?:minSdkVersion|sdkVersion):'31'$", badging_text, re.MULTILINE):
        raise ValueError("expected minSdkVersion:'31' in APK manifest")
    if "targetSdkVersion:'36'" not in badging_text:
        raise ValueError("expected targetSdkVersion:'36' in APK manifest")
    if xmltree_text is not None:
        verify_merged_manifest_xmltree(xmltree_text)
    if nsc_xmltree_text is not None:
        verify_network_security_config_xmltree(nsc_xmltree_text)

    native_code_lines = re.findall(r"^(?:alt-)?native-code:\s*(.+)$", badging_text, re.MULTILINE)
    declared_abis = [abi for line in native_code_lines for abi in re.findall(r"'([^']+)'", line)]

    with zipfile.ZipFile(apk_path) as package:
        names = package.namelist()
        lib_entries = [n for n in names if n.startswith("lib/") and not n.endswith("/")]
        non_arm64 = [n for n in lib_entries if not n.startswith("lib/arm64-v8a/")]
        if non_arm64:
            raise ValueError(f"APK contains non-arm64-v8a lib entries: {non_arm64[0]}")

        so_entries = [n for n in lib_entries if n.endswith(".so")]
        dex_entries = [n for n in names if re.fullmatch(r"classes\d*\.dex", n)]
        if not dex_entries:
            raise ValueError("APK contains no classes*.dex payload")

        if check_dex_privacy:
            for dex_name in dex_entries:
                verify_native_binary(package.read(dex_name))

        hdpi_icons = [n for n in names if re.fullmatch(r"res/mipmap-hdpi(?:-[^/]+)?/ic_launcher\.png", n)]
        for icon_name in hdpi_icons:
            icon_bytes = package.read(icon_name)
            if len(icon_bytes) < 24 or icon_bytes[:8] != b"\x89PNG\r\n\x1a\n":
                raise ValueError(f"invalid PNG header in {icon_name}")
            width, height = struct.unpack_from(">II", icon_bytes, 16)
            if (width, height) != (72, 72):
                raise ValueError(f"expected 72x72 hdpi launcher icon in {icon_name}, got {width}x{height}")

        if so_entries:
            if declared_abis != ["arm64-v8a"]:
                raise ValueError(f"APK with native libraries must declare only arm64-v8a, got {declared_abis}")
            for so_name in so_entries:
                so_bytes = package.read(so_name)
                verify_native_binary(so_bytes)
                alignments = parse_elf64_aarch64_load_alignments(so_bytes)
                if min(alignments) < PAGE_ALIGNMENT_16K:
                    raise ValueError(f"4 KB ELF segment alignment in {so_name}: {hex(min(alignments))}")
        else:
            if native_code_lines:
                raise ValueError(f"pure DEX APK must not declare native-code, got {declared_abis}")

        return len(so_entries)


def verify(
    apk: Path,
    sdk_root: Path | None = None,
    runner: Callable[..., str] = run_tool,
    *,
    allow_debug: bool = False,
) -> None:
    sdk = sdk_root or Path(os.environ["ANDROID_HOME"])
    build_tools = sdk / "build-tools/37.0.0"
    if not allow_debug:
        runner(build_tools / "apksigner", "verify", "--verbose", apk)
        runner(build_tools / "zipalign", "-c", "-P", "16", "4", apk)
    manifest = runner(build_tools / "aapt2", "dump", "badging", apk)
    xmltree = runner(build_tools / "aapt2", "dump", "xmltree", apk, "--file", "AndroidManifest.xml")
    nsc_res_id = verify_merged_manifest_xmltree(xmltree)
    resources_text = runner(build_tools / "aapt2", "dump", "resources", apk)
    nsc_paths = resolve_network_security_config_paths(apk, nsc_res_id, resources_text)
    for nsc_path in nsc_paths:
        nsc_xmltree = runner(build_tools / "aapt2", "dump", "xmltree", apk, "--file", nsc_path)
        verify_network_security_config_xmltree(nsc_xmltree)
    so_count = verify_apk_archive_and_manifest(
        apk,
        manifest,
        xmltree,
        nsc_xmltree_text=None,
        check_dex_privacy=not allow_debug,
    )
    mode = f"{so_count} arm64-v8a native libraries (16 KB ELF)" if so_count else "pure DEX (0 native libraries)"
    variant = "debug ARM64 APK" if allow_debug else "signed ARM64 APK"
    print(f"PASS: {variant}, Android 12+ (target 36), {mode}, networkSecurityConfig (127.0.0.1 only) & ABI checks ok")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Verify CloudTune ARM64 Android APK.")
    parser.add_argument("--debug", action="store_true", help="Verify unsigned/debug APK manifest, ABI, and 16 KB ELF alignment")
    parser.add_argument("apk", type=Path, help="Path to APK")
    args = parser.parse_args()
    verify(args.apk.resolve(strict=True), allow_debug=args.debug)

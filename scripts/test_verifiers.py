from pathlib import Path
import plistlib
import struct
import tempfile
import unittest
import zipfile
import zlib

from verify_android import (
    ELFCLASS64,
    ELFDATA2LSB,
    ELF_MAGIC,
    EM_AARCH64,
    PT_LOAD,
    verify as verify_android_apk,
    verify_apk_archive_and_manifest,
    verify_network_security_config_xmltree,
)
from verify_icons import (
    PNG_SIGNATURE,
    decode_png,
    verify_ios_png,
    verify_macos_icns,
)
from verify_ipa import verify_ipa
from verify_native_privacy import verify_native_binary

REPO_ROOT = Path(__file__).resolve().parent.parent


def make_png_Chunk(chunk_type: bytes, payload: bytes) -> bytes:
    crc = zlib.crc32(payload, zlib.crc32(chunk_type)) & 0xFFFFFFFF
    return struct.pack(">I4s", len(payload), chunk_type) + payload + struct.pack(">I", crc)


def encode_rgba_png(width: int, height: int, raw_scanlines: bytes, color_type: int = 6) -> bytes:
    ihdr = struct.pack(">IIBBBBB", width, height, 8, color_type, 0, 0, 0)
    compressed = zlib.compress(raw_scanlines, level=1)
    return (
        PNG_SIGNATURE
        + make_png_Chunk(b"IHDR", ihdr)
        + make_png_Chunk(b"IDAT", compressed)
        + make_png_Chunk(b"IEND", b"")
    )


def packbits_rle_zero_argb(width: int, height: int) -> bytes:
    remaining = width * height * 4
    out = bytearray(b"ARGB")
    while remaining > 0:
        run = min(remaining, 130)
        if run >= 3:
            out.append(run + 125)
            out.append(0)
            remaining -= run
        else:
            out.append(run - 1)
            out.extend(b"\x00" * run)
            remaining = 0
    return bytes(out)


def build_icns_container(chunks: list[tuple[bytes, bytes]]) -> bytes:
    body = bytearray()
    for tag, payload in chunks:
        body.extend(struct.pack(">4sI", tag, 8 + len(payload)))
        body.extend(payload)
    return struct.pack(">4sI", b"icns", 8 + len(body)) + bytes(body)


def make_elf64_so(p_align: int = 0x4000, machine: int = EM_AARCH64, extra_payload: bytes = b"") -> bytes:
    e_ident = ELF_MAGIC + bytes([ELFCLASS64, ELFDATA2LSB, 1]) + b"\x00" * 9
    ehdr = e_ident + struct.pack(
        "<HHIQQQIHHHHHH",
        3,
        machine,
        1,
        0,
        64,
        0,
        0,
        64,
        56,
        1,
        0,
        0,
        0,
    )
    phdr = struct.pack("<IIQQQQQQ", PT_LOAD, 5, 0, 0, 0, 120, 120, p_align)
    return ehdr + phdr + extra_payload


class VerifierSuiteTests(unittest.TestCase):
    def _build_zip(self, suffix: str, entries: dict[str, bytes]) -> Path:
        tmp = tempfile.NamedTemporaryFile(suffix=suffix, delete=False)
        tmp.close()
        path = Path(tmp.name)
        with zipfile.ZipFile(path, "w") as zf:
            for name, content in entries.items():
                zf.writestr(name, content)
        self.addCleanup(lambda: path.unlink(missing_ok=True))
        return path

    def test_native_privacy_rejects_home_and_temp_paths_without_echoing(self):
        for secret in (
            b"/Users/fixture-secret/Library/Developer/Xcode/DerivedData/app",
            b"/home/fixture-secret/workspace/build/output",
            b"/private/var/folders/cd/z987/C/fixture-secret/cache",
        ):
            with self.assertRaises(ValueError) as raised:
                verify_native_binary(secret)
            self.assertNotIn("fixture-secret", str(raised.exception))

        verify_native_binary(b"/build/CloudTune/Sources/CloudTuneCore/Models.swift")

    def test_verify_ipa_accepts_device_ios_and_rejects_simulator_or_bad_ats(self):
        good_plist = plistlib.dumps({
            "CFBundleExecutable": "CloudTuneIOS",
            "NSAppTransportSecurity": {
                "NSAllowsArbitraryLoads": False,
                "NSExceptionDomains": {
                    "127.0.0.1": {"NSExceptionAllowsInsecureHTTPLoads": True},
                },
            },
        })
        ipa = self._build_zip(".ipa", {
            "Payload/CloudTuneIOS.app/Info.plist": good_plist,
            "Payload/CloudTuneIOS.app/CloudTuneIOS": b"\xcf\xfa\xed\xfe-clean-arm64-macho",
        })
        verify_ipa(ipa, vtool_runner=lambda _: "Load command 1\n      cmd LC_BUILD_VERSION\n platform IOS\n    minos 17.0\n")

        with self.assertRaisesRegex(ValueError, "IOSSIMULATOR"):
            verify_ipa(
                ipa,
                vtool_runner=lambda _: "Load command 1\n      cmd LC_BUILD_VERSION\n platform IOSSIMULATOR\n    minos 17.0\n",
            )

        bad_ats_plist = plistlib.dumps({
            "CFBundleExecutable": "CloudTuneIOS",
            "NSAppTransportSecurity": {"NSAllowsArbitraryLoads": True},
        })
        bad_ipa = self._build_zip(".ipa", {
            "Payload/CloudTuneIOS.app/Info.plist": bad_ats_plist,
            "Payload/CloudTuneIOS.app/CloudTuneIOS": b"\xcf\xfa\xed\xfe-clean",
        })
        with self.assertRaisesRegex(ValueError, "NSAllowsArbitraryLoads"):
            verify_ipa(bad_ipa, vtool_runner=lambda _: " platform IOS\n")

    def test_verify_android_checks_16k_elf_manifest_security_and_abi(self):
        good_xmltree = "E: application\n  A: android:networkSecurityConfig(0x01010527)=@0x7f0e0001\n"
        good_nsc_xmltree = (
            "E: network-security-config (line=2)\n"
            "  E: base-config (line=3)\n"
            "    A: cleartextTrafficPermitted=false\n"
            "  E: domain-config (line=4)\n"
            "    A: cleartextTrafficPermitted=true\n"
            "    E: domain (line=5)\n"
            "      A: includeSubdomains=false\n"
            "      T: '127.0.0.1'\n"
        )
        badging = "sdkVersion:'31'\ntargetSdkVersion:'36'\nnative-code: 'arm64-v8a'\n"

        apk_ok = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/mipmap-hdpi-v4/ic_launcher.png": b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" + struct.pack(">II", 72, 72) + b"\x08\x06\x00\x00\x00",
            "res/xml/network_security_config.xml": b"binary-xml-placeholder",
        })
        self.assertEqual(verify_apk_archive_and_manifest(apk_ok, badging, good_xmltree, nsc_xmltree_text=good_nsc_xmltree), 1)

        # Reject non-127.0.0.1 cleartext domains, cleartext base-config, includeSubdomains=true, or debug-overrides
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_network_security_config_xmltree(good_nsc_xmltree.replace("127.0.0.1", "cloud.189.cn"))
        with self.assertRaisesRegex(ValueError, "base-config"):
            verify_network_security_config_xmltree(good_nsc_xmltree.replace("cleartextTrafficPermitted=false", "cleartextTrafficPermitted=true"))
        with self.assertRaisesRegex(ValueError, "includeSubdomains"):
            verify_network_security_config_xmltree(good_nsc_xmltree.replace("includeSubdomains=false", "includeSubdomains=true"))
        with self.assertRaisesRegex(ValueError, "debug-overrides"):
            verify_network_security_config_xmltree(good_nsc_xmltree + "  E: debug-overrides (line=8)\n")

        apk_bad_hdpi = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/mipmap-hdpi-v4/ic_launcher.png": b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" + struct.pack(">II", 49, 49) + b"\x08\x06\x00\x00\x00",
        })
        with self.assertRaisesRegex(ValueError, "72x72 hdpi"):
            verify_apk_archive_and_manifest(apk_bad_hdpi, badging, good_xmltree)

        apk_4k = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean",
            "lib/arm64-v8a/libbad.so": make_elf64_so(0x1000),
        })
        with self.assertRaisesRegex(ValueError, "4 KB ELF"):
            verify_apk_archive_and_manifest(apk_4k, badging, good_xmltree)

        with self.assertRaisesRegex(ValueError, "usesCleartextTraffic"):
            verify_apk_archive_and_manifest(
                apk_ok,
                badging,
                good_xmltree + "  A: android:usesCleartextTraffic(0x010104ec)=(type 0x12)0xffffffff\n",
            )

        apk_debug_dex_path = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00/home/fixture-secret/workspace/MainActivity.kt\x00",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/mipmap-hdpi-v4/ic_launcher.png": b"\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR" + struct.pack(">II", 72, 72) + b"\x08\x06\x00\x00\x00",
            "res/xml/network_security_config.xml": b"binary-xml-placeholder",
        })
        with self.assertRaisesRegex(ValueError, "home path"):
            verify_apk_archive_and_manifest(apk_debug_dex_path, badging, good_xmltree)

        # Verify resource table resolution for both unobfuscated and obfuscated paths,
        # plus rejection of decoy res/xml/network_security_config.xml when manifest points elsewhere.
        apk_obfuscated_nsc = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/8G.xml": b"binary-xml-placeholder",
        })
        apk_decoy_nsc = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/xml/network_security_config.xml": b"benign-decoy-placeholder",
            "res/xml/real_evil_nsc.xml": b"evil-nsc-placeholder",
        })
        evil_manifest_xmltree = "E: application\n  A: android:networkSecurityConfig(0x01010527)=@0x7f0e0002\n"
        unresolvable_manifest_xmltree = "E: application\n  A: android:networkSecurityConfig(0x01010527)=@0x7f0e9999\n"
        evil_nsc_xmltree = good_nsc_xmltree.replace("127.0.0.1", "cloud.189.cn")

        resources_by_apk = {
            apk_ok: "  resource 0x7f0e0001 xml/network_security_config\n    () (file) res/xml/network_security_config.xml type=XML\n",
            apk_debug_dex_path: "  resource 0x7f0e0001 xml/network_security_config\n    () (file) res/xml/network_security_config.xml type=XML\n",
            apk_obfuscated_nsc: "  resource 0x7f0e0001 xml/network_security_config\n    () (file) res/8G.xml type=XML\n",
            apk_decoy_nsc: (
                "  resource 0x7f0e0001 xml/network_security_config\n"
                "    () (file) res/xml/network_security_config.xml type=XML\n"
                "  resource 0x7f0e0002 xml/real_evil_nsc\n"
                "    () (file) res/xml/real_evil_nsc.xml type=XML\n"
            ),
        }

        invoked_tools: list[str] = []
        manifest_override: dict[Path, str] = {}

        def fake_runner(tool: Path, *args: object) -> str:
            invoked_tools.append(Path(tool).name)
            if Path(tool).name == "aapt2" and args and args[0] == "dump":
                target_apk = Path(str(args[2]))
                if args[1] == "badging":
                    return badging
                if args[1] == "resources":
                    return resources_by_apk[target_apk]
                if args[1] == "xmltree":
                    if "--file" in args:
                        file_arg = str(args[args.index("--file") + 1])
                        if file_arg == "AndroidManifest.xml":
                            return manifest_override.get(target_apk, good_xmltree)
                        if file_arg in ("res/xml/network_security_config.xml", "res/8G.xml"):
                            return good_nsc_xmltree
                        if file_arg == "res/xml/real_evil_nsc.xml":
                            return evil_nsc_xmltree
            return ""

        verify_android_apk(apk_ok, sdk_root=Path("/tmp/fake-sdk"), runner=fake_runner, allow_debug=False)
        self.assertEqual(invoked_tools, ["apksigner", "zipalign", "aapt2", "aapt2", "aapt2", "aapt2"])

        invoked_tools.clear()
        verify_android_apk(apk_obfuscated_nsc, sdk_root=Path("/tmp/fake-sdk"), runner=fake_runner, allow_debug=False)
        self.assertEqual(invoked_tools, ["apksigner", "zipalign", "aapt2", "aapt2", "aapt2", "aapt2"])

        invoked_tools.clear()
        verify_android_apk(apk_debug_dex_path, sdk_root=Path("/tmp/fake-sdk"), runner=fake_runner, allow_debug=True)
        self.assertEqual(invoked_tools, ["aapt2", "aapt2", "aapt2", "aapt2"])

        # Decoy res/xml/network_security_config.xml must NOT bypass manifest @0x7f0e0002 -> res/xml/real_evil_nsc.xml
        manifest_override[apk_decoy_nsc] = evil_manifest_xmltree
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_decoy_nsc, sdk_root=Path("/tmp/fake-sdk"), runner=fake_runner, allow_debug=False)

        # Unresolvable manifest resource ID must fail even when decoy res/xml/network_security_config.xml exists
        manifest_override[apk_decoy_nsc] = unresolvable_manifest_xmltree
        with self.assertRaisesRegex(ValueError, "failed to resolve"):
            verify_android_apk(apk_decoy_nsc, sdk_root=Path("/tmp/fake-sdk"), runner=fake_runner, allow_debug=False)

        # Multi-config resource table: benign default () plus permissive (v24) must be caught
        apk_multiconfig = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/xml/network_security_config.xml": b"benign",
            "res/xml-v24/network_security_config.xml": b"evil",
        })
        resources_by_apk[apk_multiconfig] = (
            "  resource 0x7f0e0001 xml/network_security_config\n"
            "    () (file) res/xml/network_security_config.xml type=XML\n"
            "    (v24) (file) res/xml-v24/network_security_config.xml type=XML\n"
        )
        manifest_override[apk_multiconfig] = good_xmltree

        # Resource aliases (hex @0x... and symbolic @xml/...), extensionless obfuscated paths, cycles, and unsupported entries
        apk_alias_and_extless = self._build_zip(".apk", {
            "classes.dex": b"dex\n039\x00clean-bytecode",
            "lib/arm64-v8a/libandroidx.graphics.path.so": make_elf64_so(0x4000),
            "res/xml/network_security_config.xml": b"benign",
            "res/xml/real_evil_nsc.xml": b"evil",
            "res/8G": b"extensionless-good",
        })

        def extended_runner(tool: Path, *args: object) -> str:
            if Path(tool).name == "aapt2" and len(args) >= 3 and args[0] == "dump" and args[1] == "xmltree" and "--file" in args:
                file_arg = str(args[args.index("--file") + 1])
                if file_arg == "res/xml-v24/network_security_config.xml":
                    return evil_nsc_xmltree
                if file_arg == "res/8G":
                    return good_nsc_xmltree
            return fake_runner(tool, *args)

        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_multiconfig, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Hex alias under (v28) pointing to permissive XML must NOT be silently ignored
        resources_by_apk[apk_alias_and_extless] = (
            "  resource 0x7f0e0001 xml/network_security_config\n"
            "    () (file) res/xml/network_security_config.xml type=XML\n"
            "    (v28) @0x7f0e0002\n"
            "  resource 0x7f0e0002 xml/real_evil_nsc\n"
            "    () (file) res/xml/real_evil_nsc.xml type=XML\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Symbolic alias @xml/real_evil_nsc must be resolved and caught
        resources_by_apk[apk_alias_and_extless] = (
            "  resource 0x7f0e0001 xml/network_security_config\n"
            "    () @xml/real_evil_nsc\n"
            "  resource 0x7f0e0002 com.gosu.cloudtune:xml/real_evil_nsc\n"
            "    () (file) res/xml/real_evil_nsc.xml type=XML\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Cyclic resource alias must fail closed
        resources_by_apk[apk_alias_and_extless] = (
            "  resource 0x7f0e0001 xml/a\n"
            "    () @0x7f0e0002\n"
            "  resource 0x7f0e0002 xml/b\n"
            "    () @0x7f0e0001\n"
        )
        with self.assertRaisesRegex(ValueError, "cyclic"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Unsupported non-file entry under matched resource must fail closed
        resources_by_apk[apk_alias_and_extless] = (
            "  resource 0x7f0e0001 xml/network_security_config\n"
            "    () (file) res/xml/network_security_config.xml type=XML\n"
            "    (v28) (null)\n"
        )
        with self.assertRaisesRegex(ValueError, "unsupported"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Extensionless obfuscated resource path res/8G resolves and validates
        resources_by_apk[apk_alias_and_extless] = (
            "  resource 0x7f0e0001 xml/network_security_config\n"
            "    () (file) res/8G type=XML\n"
        )
        verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Real aapt2 Package header + package-qualified alias @com.gosu.cloudtune:xml/real_evil_nsc
        resources_by_apk[apk_alias_and_extless] = (
            "Binary APK\n"
            "Package name=android id=01\n"
            "  type xml id=0e entryCount=1\n"
            "    resource 0x010e0002 xml/real_evil_nsc\n"
            "      () (file) res/8G type=XML\n"
            "Package name=com.gosu.cloudtune id=7f\n"
            "  type xml id=0e entryCount=2\n"
            "    resource 0x7f0e0001 xml/network_security_config\n"
            "      () @com.gosu.cloudtune:xml/real_evil_nsc\n"
            "    resource 0x7f0e0002 xml/real_evil_nsc\n"
            "      () (file) res/xml/real_evil_nsc.xml type=XML\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Unqualified @xml/real_evil_nsc inside com.gosu.cloudtune must resolve to its own package, not android's benign resource
        resources_by_apk[apk_alias_and_extless] = (
            "Binary APK\n"
            "Package name=android id=01\n"
            "  type xml id=0e entryCount=1\n"
            "    resource 0x010e0002 xml/real_evil_nsc\n"
            "      () (file) res/8G type=XML\n"
            "Package name=com.gosu.cloudtune id=7f\n"
            "  type xml id=0e entryCount=2\n"
            "    resource 0x7f0e0001 xml/network_security_config\n"
            "      () @xml/real_evil_nsc\n"
            "    resource 0x7f0e0002 xml/real_evil_nsc\n"
            "      () (file) res/xml/real_evil_nsc.xml type=XML\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_android_apk(apk_alias_and_extless, sdk_root=Path("/tmp/fake-sdk"), runner=extended_runner, allow_debug=False)

        # Nested <domain-config cleartextTrafficPermitted="false"> must not clear outer cleartext=true scope
        nested_trailing_evil_xmltree = (
            "E: network-security-config (line=2)\n"
            "  E: base-config (line=3)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0x0\n"
            "  E: domain-config (line=4)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0xffffffff\n"
            "    E: domain (line=5)\n"
            "      A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "      T: '127.0.0.1'\n"
            "    E: domain-config (line=6)\n"
            "      A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0x0\n"
            "      E: domain (line=7)\n"
            "        A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "        T: 'safe.example.invalid'\n"
            "    E: domain (line=9)\n"
            "      A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "      T: 'evil.example.invalid'\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_network_security_config_xmltree(nested_trailing_evil_xmltree)

        # Nested <domain-config> omitting cleartextTrafficPermitted inherits parent's true
        nested_inherited_evil_xmltree = (
            "E: network-security-config (line=2)\n"
            "  E: base-config (line=3)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0x0\n"
            "  E: domain-config (line=4)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0xffffffff\n"
            "    E: domain (line=5)\n"
            "      A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "      T: '127.0.0.1'\n"
            "    E: domain-config (line=6)\n"
            "      E: domain (line=7)\n"
            "        A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "        T: 'inherited.example.invalid'\n"
        )
        with self.assertRaisesRegex(ValueError, "127.0.0.1"):
            verify_network_security_config_xmltree(nested_inherited_evil_xmltree)

        # Duplicate <base-config> must fail closed even if a later <base-config> sets false
        duplicate_base_xmltree = (
            "E: network-security-config (line=2)\n"
            "  E: base-config (line=3)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0xffffffff\n"
            "  E: base-config (line=4)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0x0\n"
            "  E: domain-config (line=5)\n"
            "    A: cleartextTrafficPermitted(0x010104ec)=(type 0x12)0xffffffff\n"
            "    E: domain (line=6)\n"
            "      A: includeSubdomains(0x010104ed)=(type 0x12)0x0\n"
            "      T: '127.0.0.1'\n"
        )
        with self.assertRaisesRegex(ValueError, "base-config"):
            verify_network_security_config_xmltree(duplicate_base_xmltree)

    def _write_temp_file(self, suffix: str, content: bytes) -> Path:
        tmp = tempfile.NamedTemporaryFile(suffix=suffix, delete=False)
        tmp.write(content)
        tmp.close()
        path = Path(tmp.name)
        self.addCleanup(lambda: path.unlink(missing_ok=True))
        return path

    def test_png_decoder_handles_all_five_row_filters(self):
        # 2x5 RGBA image exercising filters 0 (None), 1 (Sub), 2 (Up), 3 (Average), 4 (Paeth)
        rows = [
            bytearray([10, 20, 30, 255, 40, 50, 60, 255]),
            bytearray([15, 35, 55, 255, 80, 90, 100, 255]),
            bytearray([25, 45, 65, 255, 95, 110, 125, 255]),
            bytearray([60, 80, 100, 255, 130, 150, 170, 255]),
            bytearray([90, 120, 150, 255, 200, 210, 220, 255]),
        ]

        def paeth(a: int, b: int, c: int) -> int:
            p = a + b - c
            pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
            if pa <= pb and pa <= pc:
                return a
            return b if pb <= pc else c

        encoded = bytearray()
        prev = bytearray(8)
        for ftype, row in enumerate(rows):
            encoded.append(ftype)
            for i in range(8):
                a = row[i - 4] if i >= 4 else 0
                b = prev[i]
                c = prev[i - 4] if i >= 4 else 0
                pred = (0, a, b, (a + b) >> 1, paeth(a, b, c))[ftype]
                encoded.append((row[i] - pred) & 0xFF)
            prev = row

        decoded = decode_png(encode_rgba_png(2, 5, bytes(encoded)))
        self.assertEqual((decoded.width, decoded.height), (2, 5))
        self.assertEqual(decoded.rgba, b"".join(bytes(r) for r in rows))

    def test_verify_icons_rejects_transparent_icns_png_and_argb_blocks(self):
        transparent_128_png = encode_rgba_png(128, 128, b"\x00" + (b"\x00" * (128 * 4)) + (b"\x00" + b"\x00" * (128 * 4)) * 127)
        transparent_16_argb = packbits_rle_zero_argb(16, 16)
        transparent_32_argb = packbits_rle_zero_argb(32, 32)

        bad_icns_argb_first = self._write_temp_file(
            ".icns",
            build_icns_container([
                (b"ic04", transparent_16_argb),
                (b"ic05", transparent_32_argb),
                (b"ic07", transparent_128_png),
            ]),
        )
        with self.assertRaisesRegex(ValueError, "ic04.*alpha ratio"):
            verify_macos_icns(bad_icns_argb_first)

        bad_icns_png_first = self._write_temp_file(
            ".icns",
            build_icns_container([
                (b"ic07", transparent_128_png),
                (b"ic04", transparent_16_argb),
            ]),
        )
        with self.assertRaisesRegex(ValueError, "ic07.*alpha ratio"):
            verify_macos_icns(bad_icns_png_first)

    def test_verify_icons_rejects_corner_transparent_ios_1024_png(self):
        width = height = 1024
        # Build contrasting interior pixels with transparent 4 corners (simulating rounded mask bug)
        top_bottom_row = bytearray(1 + width * 4)
        top_bottom_row[0] = 0
        for x in range(width):
            alpha = 0 if (x == 0 or x == width - 1) else 255
            val = 20 if x < 512 else 240
            base = 1 + x * 4
            top_bottom_row[base : base + 4] = bytes((val, val, val, alpha))

        mid_row = bytearray(1 + width * 4)
        mid_row[0] = 0
        for x in range(width):
            val = 20 if x < 512 else 240
            base = 1 + x * 4
            mid_row[base : base + 4] = bytes((val, val, val, 255))

        raw = bytes(top_bottom_row) + bytes(mid_row) * (height - 2) + bytes(top_bottom_row)
        bad_ios_png = self._write_temp_file(".png", encode_rgba_png(width, height, raw))
        with self.assertRaisesRegex(ValueError, "100% opaque"):
            verify_ios_png(bad_ios_png)

    def test_verify_icons_accepts_repository_macos_icns_and_ios_png(self):
        icns_blocks = verify_macos_icns(REPO_ROOT / "Packaging/macos/AppIcon.icns")
        self.assertGreaterEqual(len(icns_blocks), 8)
        self.assertIn("ic10", icns_blocks)
        ios_img = verify_ios_png(
            REPO_ROOT / "ios/CloudTuneIOS/Assets.xcassets/AppIcon.appiconset/AppIcon-1024.png"
        )
        self.assertEqual((ios_img.width, ios_img.height), (1024, 1024))


if __name__ == "__main__":
    unittest.main()

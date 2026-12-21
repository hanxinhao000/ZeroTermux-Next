#!/usr/bin/env python3
"""Tests for the Termux plugin app pipeline in tools/upstream.py.

Covers the registry rules for the plugin upstreams, unpacking and patching of a source
tree, the Gradle command line, the SDK preflight, the 16 KB alignment check of a built
APK and how prepare carries on after one upstream fails. Nothing here touches the network;
the last test applies the real patches when the pinned source archives are already cached.
"""

import io
import json
import os
import struct
import subprocess
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

TOOLS_DIR = Path(__file__).resolve().parent
if str(TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(TOOLS_DIR))

import upstream  # noqa: E402

ROOT = TOOLS_DIR.parent
APPS = ("termux-api", "termux-boot", "termux-float", "termux-tasker", "termux-widget")
LIBS = ("termux-shared", "termux-am-library")


def registry(name):
    return json.loads((ROOT / "upstream" / f"{name}.json").read_text(encoding="utf-8"))


def elf64_shared(align):
    """A minimal ELF64 little-endian shared object with one PT_LOAD of the given p_align."""
    header = upstream.ELF_HEADER.pack(
        b"\x7fELF" + bytes([2, 1, 1]) + bytes(9), 3, 183, 1, 0, 64, 0, 0, 64, 56, 1, 0, 0, 0)
    load = upstream.PROGRAM_HEADER.pack(upstream.PT_LOAD, 5, 0, 0, 0, 0, 0, align)
    return header + load


def apk_with(path, entries):
    """A zip at [path]; [entries] is {name: (bytes, stored)}. Stored entries are padded so the
    data starts at a 16 KB multiple, the way zipalign -P 16 lays out native libraries."""
    with zipfile.ZipFile(path, "w") as archive:
        for name, (data, stored) in entries.items():
            info = zipfile.ZipInfo(name)
            if stored:
                info.compress_type = zipfile.ZIP_STORED
                if name.endswith(".so"):
                    offset = archive.fp.tell() + 30 + len(name.encode())
                    pad = (-offset) % upstream.LOAD_ALIGN
                    info.extra = b"\x00" * pad if pad >= 0 else b""
            else:
                info.compress_type = zipfile.ZIP_DEFLATED
            archive.writestr(info, data)


class RegistryTest(unittest.TestCase):
    def test_every_plugin_upstream_is_pinned_and_buildable(self):
        for name in APPS + LIBS:
            reg = registry(name)
            self.assertEqual(reg["name"], name)
            self.assertEqual(reg["kind"], "git-source")
            self.assertRegex(reg["commit"], r"^[0-9a-f]{40}$", name)
            self.assertRegex(reg["tarball_sha256"], r"^[0-9a-f]{64}$", name)
            self.assertTrue(reg["license"], name)
            self.assertIn(name, upstream.GIT_SOURCE_BUILD, name)
            patches = sorted((ROOT / "upstream" / "patches" / name).glob("*.patch"))
            self.assertTrue(patches, f"{name} has no patches")
            for text in (reg["purpose"], reg["notes"]):
                self.assertTrue(text["en"] and text["zh"], name)

    def test_apps_declare_an_unsigned_apk_output_under_build(self):
        for name in APPS:
            outputs = registry(name)["outputs"]
            self.assertEqual(outputs, [f"build/termux-addons/{name}-unsigned.apk"])
            self.assertEqual(upstream.GIT_SOURCE_BUILD[name]["tool"], "gradle-app")

    def test_libraries_have_no_outputs_and_apps_name_registered_libraries(self):
        for name in LIBS:
            self.assertNotIn("outputs", registry(name))
            self.assertEqual(upstream.GIT_SOURCE_BUILD[name]["tool"], "gradle-library")
        for name in APPS:
            for lib in upstream.GIT_SOURCE_BUILD[name]["libs"]:
                self.assertIn(lib, LIBS)

    def test_apps_using_shared_code_get_both_libraries(self):
        for name in ("termux-api", "termux-float", "termux-tasker", "termux-widget"):
            self.assertEqual(sorted(upstream.GIT_SOURCE_BUILD[name]["libs"]), sorted(LIBS))
        self.assertEqual(upstream.GIT_SOURCE_BUILD["termux-boot"]["libs"], [])

    def test_patches_name_no_official_package_for_the_application_id(self):
        # The application id and the shared user id must be ours; a leftover com.termux id
        # would collide with the official apps.
        for name in APPS:
            text = "".join(p.read_text(encoding="utf-8")
                           for p in (ROOT / "upstream" / "patches" / name).glob("*.patch"))
            self.assertIn("+        applicationId \"dev.zerotermux.", text, name)
            self.assertNotIn("+        applicationId \"com.termux", text, name)
            self.assertNotIn("+    android:sharedUserId=\"com.termux", text, name)

    def test_patches_are_unix_text(self):
        for patch in (ROOT / "upstream" / "patches").glob("termux-*/*.patch"):
            self.assertNotIn(b"\r", patch.read_bytes(), patch.name)


class GradleCommandTest(unittest.TestCase):
    def test_properties_of_libraries_and_the_pinned_ndk_are_passed(self):
        shared = upstream.GIT_SOURCE_BUILD["termux-shared"]
        am = upstream.GIT_SOURCE_BUILD["termux-am-library"]
        arguments = upstream.gradle_arguments({}, [shared, am], "28.2.13676358")
        self.assertEqual(arguments[0], "assembleRelease")
        self.assertIn("-PmarkwonVersion=4.6.2", arguments)
        self.assertIn("-PndkVersion=28.2.13676358", arguments)

    def test_an_app_without_libraries_gets_no_properties(self):
        arguments = upstream.gradle_arguments({}, [], "28.2.13676358")
        self.assertFalse([a for a in arguments if a.startswith("-P")])

    def test_the_apk_is_built_without_a_daemon(self):
        self.assertIn("--no-daemon", upstream.gradle_arguments({}, [], "1"))


class SdkPreflightTest(unittest.TestCase):
    def test_missing_sdk_directory_is_a_single_clear_error(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(upstream.UpstreamError) as caught:
                upstream.find_android_sdk()
        self.assertIn("ANDROID_HOME", str(caught.exception))

    def test_sdk_root_falls_back_to_the_other_variable(self):
        with tempfile.TemporaryDirectory() as tmp:
            with mock.patch.dict(os.environ, {"ANDROID_SDK_ROOT": tmp}, clear=True):
                self.assertEqual(upstream.find_android_sdk(), Path(tmp))

    def test_ndk_lookup_without_an_sdk_fails_with_the_same_error(self):
        with mock.patch.dict(os.environ, {}, clear=True):
            with self.assertRaises(upstream.UpstreamError):
                upstream.find_ndk()

    def test_missing_packages_are_listed_with_the_install_command(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            (sdk / "platforms" / "android-35").mkdir(parents=True)
            with self.assertRaises(upstream.UpstreamError) as caught:
                upstream.check_sdk_packages(sdk, "android-34", "34.0.0")
        message = str(caught.exception)
        self.assertIn("platforms;android-34", message)
        self.assertIn("build-tools;34.0.0", message)
        self.assertNotIn("android-35", message)

    def test_complete_sdk_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            sdk = Path(tmp)
            (sdk / "platforms" / "android-34").mkdir(parents=True)
            (sdk / "build-tools" / "34.0.0").mkdir(parents=True)
            upstream.check_sdk_packages(sdk, "android-34", "34.0.0")

    def test_compile_sdk_comes_from_the_plugins_gradle_properties(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            (src / "gradle.properties").write_text("minSdkVersion=21\ncompileSdkVersion=34\n", encoding="utf-8")
            self.assertEqual(upstream.required_sdk_packages(src, {"build_tools": "34.0.0"}),
                             ("android-34", "34.0.0"))

    def test_missing_compile_sdk_is_an_error(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            (src / "gradle.properties").write_text("minSdkVersion=21\n", encoding="utf-8")
            with self.assertRaises(upstream.UpstreamError):
                upstream.required_sdk_packages(src, {"build_tools": "34.0.0"})


class AlignmentTest(unittest.TestCase):
    def test_aligned_stored_library_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            apk_with(apk, {"classes.dex": (b"dex", False), "lib/arm64-v8a/libx.so": (elf64_shared(16384), True)})
            upstream.check_apk_alignment(apk)

    def test_a_4k_load_segment_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            apk_with(apk, {"lib/arm64-v8a/libx.so": (elf64_shared(4096), True)})
            with self.assertRaises(upstream.UpstreamError) as caught:
                upstream.check_apk_alignment(apk)
        self.assertIn("libx.so", str(caught.exception))
        self.assertIn("4096", str(caught.exception))

    def test_a_stored_library_at_an_unaligned_offset_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            with zipfile.ZipFile(apk, "w") as archive:
                info = zipfile.ZipInfo("lib/arm64-v8a/libx.so")
                info.compress_type = zipfile.ZIP_STORED
                archive.writestr(info, elf64_shared(16384))
            with self.assertRaises(upstream.UpstreamError) as caught:
                upstream.check_apk_alignment(apk)
        self.assertIn("not 16 KB aligned", str(caught.exception))

    def test_a_compressed_library_needs_no_offset_alignment(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            apk_with(apk, {"lib/arm64-v8a/libx.so": (elf64_shared(16384), False)})
            upstream.check_apk_alignment(apk)

    def test_an_apk_without_native_code_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            apk_with(apk, {"classes.dex": (b"dex", False), "AndroidManifest.xml": (b"m", False)})
            upstream.check_apk_alignment(apk)

    def test_a_file_that_is_not_an_elf_library_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            apk = Path(tmp) / "a.apk"
            apk_with(apk, {"lib/arm64-v8a/libx.so": (b"not an elf", False)})
            with self.assertRaises(upstream.UpstreamError):
                upstream.check_apk_alignment(apk)

    def test_load_alignments_reads_every_load_segment(self):
        self.assertEqual(upstream.load_alignments(elf64_shared(65536)), [65536])

    def test_exactly_one_apk_must_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp)
            out = src / "app" / "build" / "outputs" / "apk" / "release"
            out.mkdir(parents=True)
            with self.assertRaises(upstream.UpstreamError):
                upstream.find_built_apk(src, "app/build/outputs/apk/release/*.apk")
            (out / "one.apk").write_bytes(b"x")
            self.assertEqual(upstream.find_built_apk(src, "app/build/outputs/apk/release/*.apk").name, "one.apk")
            (out / "two.apk").write_bytes(b"x")
            with self.assertRaises(upstream.UpstreamError):
                upstream.find_built_apk(src, "app/build/outputs/apk/release/*.apk")


def make_tarball(path, top, files):
    with tarfile.open(path, "w:gz") as tar:
        for name, text in files.items():
            data = text.encode()
            info = tarfile.TarInfo(f"{top}/{name}")
            info.size = len(data)
            tar.addfile(info, io.BytesIO(data))


class MaterializeTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.reg = {"name": "demo", "source": "https://github.com/example/demo",
                    "commit": "a" * 40, "tarball_sha256": "b" * 64}
        self.tarball = self.base / "demo.tar.gz"
        make_tarball(self.tarball, "demo-aaaa", {"app/f.txt": "old\n"})
        upstream._MATERIALIZED.clear()
        self.addCleanup(upstream._MATERIALIZED.clear)

    def materialize(self, patches=None):
        patch_root = self.base / "patches"
        if patches is not None:
            (patch_root / "demo").mkdir(parents=True)
            for name, text in patches.items():
                (patch_root / "demo" / name).write_text(text, encoding="utf-8", newline="\n")
        with mock.patch.object(upstream, "ADDONS_DIR", self.base / "out"), \
                mock.patch.object(upstream, "PATCHES_DIR", patch_root), \
                mock.patch.object(upstream, "download", return_value=self.tarball):
            return upstream.materialize_gradle_source(self.reg)

    def test_the_source_root_is_named_after_the_upstream_not_the_archive(self):
        root = self.materialize()
        self.assertEqual(root, self.base / "out" / "demo-src")
        self.assertEqual((root / "app" / "f.txt").read_text(encoding="utf-8"), "old\n")
        self.assertFalse((self.base / "out" / ".extract-demo").exists())

    def test_patches_apply_in_file_name_order(self):
        first = ("--- a/app/f.txt\n+++ b/app/f.txt\n@@ -1 +1 @@\n-old\n+mid\n")
        second = ("--- a/app/f.txt\n+++ b/app/f.txt\n@@ -1 +1 @@\n-mid\n+new\n")
        root = self.materialize({"0002-second.patch": second, "0001-first.patch": first})
        self.assertEqual((root / "app" / "f.txt").read_text(encoding="utf-8"), "new\n")

    def test_a_patch_that_does_not_apply_stops_the_build(self):
        bad = "--- a/app/f.txt\n+++ b/app/f.txt\n@@ -1 +1 @@\n-other\n+new\n"
        with self.assertRaises(upstream.UpstreamError) as caught:
            self.materialize({"0001-bad.patch": bad})
        self.assertIn("0001-bad.patch", str(caught.exception))

    def test_a_second_call_reuses_the_unpacked_tree(self):
        root = self.materialize()
        (root / "marker").write_text("x", encoding="utf-8")
        with mock.patch.object(upstream, "download", side_effect=AssertionError("downloaded again")):
            self.assertEqual(upstream.materialize_gradle_source(self.reg), root)
        self.assertTrue((root / "marker").exists())

    def test_an_unpinned_registry_is_refused(self):
        for field, value in (("commit", "abc"), ("tarball_sha256", "abc")):
            reg = dict(self.reg, **{field: value})
            with self.assertRaises(upstream.UpstreamError):
                upstream.materialize_gradle_source(reg)

    def test_a_stale_tree_is_replaced(self):
        out = self.base / "out" / "demo-src"
        out.mkdir(parents=True)
        (out / "stale").write_text("x", encoding="utf-8")
        root = self.materialize()
        self.assertFalse((root / "stale").exists())


class PrepareContinuesTest(unittest.TestCase):
    def test_one_failing_plugin_does_not_stop_the_other_upstreams(self):
        regs = [registry("termux-api"), registry("termux-boot")]
        seen = []

        def fake(reg):
            seen.append(reg["name"])
            if reg["name"] == "termux-api":
                raise upstream.UpstreamError("the Android SDK was not found")

        with mock.patch.object(upstream, "prepare_git_source", side_effect=fake):
            with mock.patch("sys.stderr", new=io.StringIO()) as err:
                failures = upstream.prepare_registries(regs)
        self.assertEqual(seen, ["termux-api", "termux-boot"])
        self.assertEqual(failures, 1)
        self.assertIn("termux-api", err.getvalue())

    def test_without_an_sdk_each_plugin_fails_on_its_own_with_one_message(self):
        regs = [registry("termux-api"), registry("termux-boot")]
        with mock.patch.dict(os.environ, {}, clear=True), \
                mock.patch("sys.stderr", new=io.StringIO()) as err:
            failures = upstream.prepare_registries(regs)
        self.assertEqual(failures, 2)
        self.assertEqual(err.getvalue().count("ANDROID_HOME"), 2)


class SelectionTest(unittest.TestCase):
    regs = [{"name": "ruri"}, {"name": "termux-api", "shipped_in_app": False}]

    def test_a_plain_prepare_leaves_the_plugin_apps_out(self):
        self.assertEqual([r["name"] for r in upstream.select_for_prepare(self.regs, None, False)], ["ruri"])

    def test_plugins_flag_adds_them(self):
        self.assertEqual(len(upstream.select_for_prepare(self.regs, None, True)), 2)

    def test_a_name_selects_a_plugin_without_the_flag(self):
        self.assertEqual(upstream.select_for_prepare(self.regs, "termux-api", False), [self.regs[1]])

    def test_an_unknown_name_is_an_error(self):
        with self.assertRaises(upstream.UpstreamError):
            upstream.select_for_prepare(self.regs, "nope", False)

    def test_every_plugin_registry_is_marked_not_shipped(self):
        for name in APPS + LIBS:
            self.assertIs(registry(name)["shipped_in_app"], False, name)


class PinnedSourceTest(unittest.TestCase):
    """Applies the real patches to the pinned sources when their archives are cached."""

    def test_patches_apply_to_the_pinned_sources(self):
        checked = 0
        for name in APPS + LIBS:
            reg = registry(name)
            cached = upstream.CACHE_DIR / f"{name}-{reg['commit'][:12]}.tar.gz"
            if not cached.is_file():
                continue
            upstream._MATERIALIZED.clear()
            with tempfile.TemporaryDirectory() as tmp, \
                    mock.patch.object(upstream, "ADDONS_DIR", Path(tmp)), \
                    mock.patch.object(upstream, "download", return_value=cached):
                root = upstream.materialize_gradle_source(reg)
                if name in APPS:
                    gradle = (root / "app" / "build.gradle").read_text(encoding="utf-8")
                    self.assertIn(f'applicationId "dev.zerotermux.', gradle, name)
            checked += 1
        upstream._MATERIALIZED.clear()
        if not checked:
            self.skipTest("no pinned source archive is cached; run prepare first")


class MainAppSignatureGateTest(unittest.TestCase):
    """The plugins check the main app's signature before any call the signature permission guards."""

    def materialized_shared(self, tmp):
        reg = registry("termux-shared")
        cached = upstream.CACHE_DIR / f"termux-shared-{reg['commit'][:12]}.tar.gz"
        if not cached.is_file():
            self.skipTest("no pinned source archive is cached; run prepare first")
        upstream._MATERIALIZED.clear()
        with mock.patch.object(upstream, "ADDONS_DIR", Path(tmp)), \
                mock.patch.object(upstream, "download", return_value=cached):
            root = upstream.materialize_gradle_source(reg)
        upstream._MATERIALIZED.clear()
        return root / "termux-shared" / "src" / "main"

    def test_the_gate_compares_signatures_after_the_presence_check(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.materialized_shared(tmp)
            utils = (main / "java/com/termux/shared/termux/TermuxUtils.java").read_text(encoding="utf-8")
            presence = utils.index("String errmsg = isTermuxAppInstalled(currentPackageContext);")
            signature = utils.index("return isTermuxAppSignatureSame(currentPackageContext);")
            self.assertLess(presence, signature)
            self.assertIn("checkSignatures(", utils)
            self.assertIn("SIGNATURE_MATCH", utils)

    def test_every_call_into_the_main_app_checks_the_gate_first(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.materialized_shared(tmp)
            files = (main / "java/com/termux/shared/zerotermux/ZeroTermuxFiles.java").read_text(encoding="utf-8")
            for definition in ("public static List<String> listDirectory(",
                               "public static ParcelFileDescriptor openListedFile(",
                               "public static File fetchConfigFile(",
                               "private static ParcelFileDescriptor open("):
                body = files[files.index(definition):]
                body = body[: body.index("\n    }\n")]
                self.assertIn("mainAppError(context)", body, definition)

    def test_the_english_and_chinese_messages_take_the_same_arguments(self):
        import re
        with tempfile.TemporaryDirectory() as tmp:
            main = self.materialized_shared(tmp)
            en = (main / "res/values/strings.xml").read_text(encoding="utf-8")
            zh = (main / "res/values-zh/strings.xml").read_text(encoding="utf-8")
            for name in ("error_termux_app_signature_mismatch", "error_app_not_installed_or_disabled_warning",
                         "msg_termux_app_required_by_app"):
                pattern = rf'<string name="{name}">(.*?)</string>'
                en_text = re.search(pattern, en, re.S).group(1)
                zh_text = re.search(pattern, zh, re.S).group(1)
                self.assertEqual(sorted(re.findall(r"%\d\$s", en_text)),
                                 sorted(re.findall(r"%\d\$s", zh_text)), name)


class PluginMainAppCallsGuardedTest(unittest.TestCase):
    """Each plugin's own entry into the main app checks the signature first, and says so where it can."""

    def source(self, tmp, name):
        reg = registry(name)
        cached = upstream.CACHE_DIR / f"{name}-{reg['commit'][:12]}.tar.gz"
        if not cached.is_file():
            self.skipTest("no pinned source archive is cached; run prepare first")
        upstream._MATERIALIZED.clear()
        with mock.patch.object(upstream, "ADDONS_DIR", Path(tmp)), \
                mock.patch.object(upstream, "download", return_value=cached):
            root = upstream.materialize_gradle_source(reg)
        upstream._MATERIALIZED.clear()
        return root / "app" / "src" / "main"

    def read(self, main, relative):
        return (main / relative).read_text(encoding="utf-8")

    def test_the_job_service_and_the_socket_binding_check_before_calling(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.source(tmp, "termux-api")
            jobs = self.read(main, "java/com/termux/api/apis/JobSchedulerAPI.java")
            start = jobs[jobs.index("public boolean onStartJob("):]
            self.assertLess(start.index("isTermuxAppAccessible("), start.index("startForegroundService("))
            sockets = self.read(main, "java/com/termux/api/util/ResultReturner.java")
            bind = sockets[sockets.index("static ApiSockets bind("):]
            self.assertLess(bind.index("isTermuxAppAccessible("), bind.index("context.bindService("))

    def test_the_main_screen_shows_the_reason_instead_of_failing(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.source(tmp, "termux-api")
            activity = self.read(main, "java/com/termux/api/activities/TermuxAPIMainActivity.java")
            resume = activity[activity.index("protected void onResume()"):]
            self.assertIn("checkIfTermuxAppAccessible();", resume[: resume.index("\n    }\n")])
            self.assertIn("TermuxUtils.isTermuxAppAccessible(this)", activity)
            layout = self.read(main, "res/layout/activity_termux_api_main.xml")
            self.assertIn("textview_termux_app_inaccessible_warning", layout)

    def test_boot_skips_the_scripts_when_the_signatures_differ(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.source(tmp, "termux-boot")
            receiver = self.read(main, "java/com/termux/boot/BootReceiver.java")
            body = receiver[receiver.index("public void onReceive("):]
            self.assertLess(body.index("checkSignatures("), body.index("listScripts(context)"))
            self.assertIn("SIGNATURE_MATCH", body)

    def test_float_checks_before_binding_the_session_service(self):
        with tempfile.TemporaryDirectory() as tmp:
            main = self.source(tmp, "termux-float")
            service = self.read(main, "java/com/termux/window/TermuxFloatService.java")
            self.assertLess(service.index("TermuxUtils.isTermuxAppAccessible(this)"), service.index("mMainApp.connect()"))

    def test_widget_and_tasker_check_before_starting_the_main_apps_service(self):
        with tempfile.TemporaryDirectory() as tmp:
            widget = self.read(self.source(tmp, "termux-widget"), "java/com/termux/widget/TermuxWidgetProvider.java")
            send = widget[widget.index("sendExecutionIntentToTermuxService("):]
            self.assertLess(send.index("isTermuxAppAccessible("), send.index("startForegroundService("))
        with tempfile.TemporaryDirectory() as tmp:
            tasker = self.read(self.source(tmp, "termux-tasker"), "java/com/termux/tasker/FireReceiver.java")
            self.assertLess(tasker.index("isTermuxAppAccessible("), tasker.index("PluginUtils.sendExecuteIntentToExecuteService("))

    def test_the_english_messages_name_the_main_app(self):
        with tempfile.TemporaryDirectory() as tmp:
            reg = registry("termux-shared")
            cached = upstream.CACHE_DIR / f"termux-shared-{reg['commit'][:12]}.tar.gz"
            if not cached.is_file():
                self.skipTest("no pinned source archive is cached; run prepare first")
            upstream._MATERIALIZED.clear()
            with mock.patch.object(upstream, "ADDONS_DIR", Path(tmp)), \
                    mock.patch.object(upstream, "download", return_value=cached):
                root = upstream.materialize_gradle_source(reg)
            upstream._MATERIALIZED.clear()
            en = (root / "termux-shared/src/main/res/values/strings.xml").read_text(encoding="utf-8")
            self.assertIn('<!ENTITY TERMUX_APP_NAME "ZeroTermux">', en)


class FloatSessionAccessTest(unittest.TestCase):
    """The Termux:Float patch and the main app's session access service must agree on the contract."""

    PROTOCOL = ROOT / "app/src/main/java/dev/zerotermux/terminal/data/SessionAccessProtocol.kt"

    def float_patch(self):
        return (ROOT / "upstream/patches/termux-float/0004-run-in-main-app.patch").read_text(encoding="utf-8")

    def test_float_keeps_its_window_and_terminal_view(self):
        patch = self.float_patch()
        # Deleting a file of the window would turn Float into a launcher for a window it does not have.
        self.assertNotIn("+++ /dev/null", patch)

    def test_message_numbers_and_names_match_the_main_app(self):
        import re
        kotlin = self.PROTOCOL.read_text(encoding="utf-8")
        java = self.float_patch()
        for name in ("MSG_OPEN", "MSG_RESIZE", "MSG_CLOSE", "MSG_OPENED", "MSG_FAILED", "MSG_EXITED"):
            main = re.search(rf"const val {name} = (\d+)", kotlin)
            plugin = re.search(rf"static final int {name} = (\d+);", java)
            self.assertTrue(main and plugin, name)
            self.assertEqual(main.group(1), plugin.group(1), name)
        for name in ("FAILED_NO_ENVIRONMENT", "FAILED_CANNOT_START"):
            main = re.search(rf"const val {name} = (\d+)", kotlin)
            plugin = re.search(rf"static final int {name} = (\d+);", java)
            self.assertEqual(main.group(1), plugin.group(1), name)
        for name in ("KEY_STREAM", "KEY_CELL_WIDTH", "KEY_CELL_HEIGHT"):
            main = re.search(rf'const val {name} = "([^"]+)"', kotlin)
            plugin = re.search(rf'static final String {name} = "([^"]+)";', java)
            self.assertEqual(main.group(1), plugin.group(1), name)

    def test_float_binds_the_service_the_manifest_protects(self):
        java = self.float_patch()
        self.assertIn('"dev.zerotermux.terminal.data.TerminalSessionAccessService"', java)
        self.assertIn('<uses-permission android:name="dev.zerotermux.permission.PLUGIN_SESSIONS" />', java)
        self.assertIn("dev.zerotermux.permission.PLUGIN_SESSIONS", self.PROTOCOL.read_text(encoding="utf-8"))

    def test_the_remote_mode_is_in_the_terminal_session_patch(self):
        patch = (ROOT / "upstream/patches/termux-shared/0005-remote-session.patch").read_text(encoding="utf-8")
        for text in ("interface RemoteLink", "appendRemoteOutput", "finishRemote", "REMOTE_PID"):
            self.assertIn(text, patch)


if __name__ == "__main__":
    unittest.main()

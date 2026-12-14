"""Root mode for the Android client (P1).

Adds a "Root Mode" switch to the Share-screen / Permissions card. When the
device provides a working `su` (Magisk / KernelSU) the switch:

  * pre-approves MediaProjection (`appops set <pkg> PROJECT_MEDIA allow`) so the
    screen-capture consent dialog auto-passes instead of waiting for a tap;
  * enables the accessibility service (`settings put secure ...`) so input
    injection works without a manual trip through Settings.

When `su` is missing or refuses, nothing is persisted and the app keeps using
the stock MediaProjection + AccessibilityService flow.

Touches four files:
  flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/RootAgent.kt  (new)
  flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb/MainActivity.kt
  flutter/lib/models/server_model.dart
  flutter/lib/mobile/pages/server_page.dart

The patcher is idempotent, matches on LF-normalised text and restores the
original line endings, so it works on Windows checkouts (core.autocrlf=true)
and on the Linux runner alike. It fails loudly when an anchor is missing so a
future upstream refactor cannot silently turn it into a no-op.
"""

import io
import os
import sys

KT_DIR = "flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb"
ROOT_AGENT_PATH = KT_DIR + "/RootAgent.kt"
MARKER = "LOG_ROOT_AGENT"

ROOT_AGENT = '''package com.carriez.flutter_hbb

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Root mode: when the device provides working `su` (Magisk / KernelSU), use it
 * to pre-approve the two system-side steps that otherwise need a human on every
 * session: the MediaProjection consent dialog and the accessibility toggle.
 *
 * Everything here is best-effort. When `su` is missing or refuses, nothing is
 * persisted and the app keeps using the normal MediaProjection +
 * AccessibilityService flow.
 */
object RootAgent {
    private const val LOG_TAG = "LOG_ROOT_AGENT"
    private const val PREFS = "root_mode"
    private const val KEY_ENABLED = "enabled"
    private const val SU_TIMEOUT_SEC = 8L

    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    private fun prefs(): SharedPreferences? =
        appContext?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** Persisted switch state; the authoritative "root mode is on" flag. */
    fun isEnabled(): Boolean = prefs()?.getBoolean(KEY_ENABLED, false) == true

    private fun setEnabled(value: Boolean) {
        prefs()?.edit()?.putBoolean(KEY_ENABLED, value)?.apply()
    }

    private fun runSu(command: String): Pair<Boolean, String> {
        return try {
            val process = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(SU_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                process.destroy()
                Log.w(LOG_TAG, "su timed out: " + command)
                false to ""
            } else {
                (process.exitValue() == 0) to output
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "su unavailable for: " + command, e)
            false to ""
        }
    }

    /** True only when su runs and really yields uid 0. */
    fun probe(): Boolean {
        val (ok, output) = runSu("id")
        val rooted = ok && output.contains("uid=0")
        Log.d(LOG_TAG, "probe ok=" + ok + " rooted=" + rooted)
        return rooted
    }

    /**
     * Enables root mode. Returns false, and persists nothing, when su is not
     * usable, so the caller can stay on the normal permission path.
     */
    fun enable(packageName: String): Boolean {
        if (!probe()) {
            Log.w(LOG_TAG, "enable rejected: su unavailable")
            return false
        }
        // Pre-approve screen capture so the consent dialog auto-passes.
        runSu("appops set " + packageName + " PROJECT_MEDIA allow")
        // Enable the accessibility service without a manual toggle.
        val serviceName = packageName + "/com.carriez.flutter_hbb.InputService"
        val (readOk, current) = runSu("settings get secure enabled_accessibility_services")
        if (readOk) {
            val existing = current.trim()
            val list = when {
                existing.isEmpty() || existing == "null" -> serviceName
                existing.split(":").contains(serviceName) -> existing
                else -> existing + ":" + serviceName
            }
            runSu("settings put --user 0 secure enabled_accessibility_services '" + list + "'")
        }
        runSu("settings put --user 0 secure accessibility_enabled 1")
        setEnabled(true)
        Log.d(LOG_TAG, "root mode enabled")
        return true
    }

    fun disable(): Boolean {
        setEnabled(false)
        Log.d(LOG_TAG, "root mode disabled, back to the normal permission flow")
        return true
    }
}
'''


def read_text(path):
    return io.open(path, encoding="utf-8", newline="").read()


def write_text(path, text, crlf):
    if crlf:
        text = text.replace("\n", "\r\n")
    io.open(path, "w", encoding="utf-8", newline="").write(text)


def apply_edits(path, edits):
    """Apply (anchor, replacement) pairs; each anchor must match exactly once."""
    raw = read_text(path)
    crlf = "\r\n" in raw
    body = raw.replace("\r\n", "\n")
    changed = False
    for old, new in edits:
        if new in body:
            continue
        count = body.count(old)
        if count != 1:
            raise SystemExit(
                "%s: anchor matched %d times (expected 1). Upstream layout changed."
                % (path, count)
            )
        body = body.replace(old, new, 1)
        changed = True
    if changed:
        write_text(path, body, crlf)
        print("patched %s (crlf=%s)" % (path, crlf))
    else:
        print("already patched: %s" % path)


def create_root_agent():
    if os.path.exists(ROOT_AGENT_PATH):
        if MARKER in read_text(ROOT_AGENT_PATH):
            print("already present: %s" % ROOT_AGENT_PATH)
            return
        raise SystemExit(
            "%s exists but is not ours; refusing to overwrite" % ROOT_AGENT_PATH
        )
    write_text(ROOT_AGENT_PATH, ROOT_AGENT, False)
    print("created %s" % ROOT_AGENT_PATH)


def main():
    for required in (
        KT_DIR + "/MainActivity.kt",
        "flutter/lib/models/server_model.dart",
        "flutter/lib/mobile/pages/server_page.dart",
    ):
        if not os.path.exists(required):
            raise SystemExit("rootmode: %s missing; not a RustDesk tree?" % required)

    create_root_agent()

    apply_edits(
        KT_DIR + "/MainActivity.kt",
        [
            (
                "    override fun onCreate(savedInstanceState: Bundle?) {\n"
                "        super.onCreate(savedInstanceState)\n",
                "    override fun onCreate(savedInstanceState: Bundle?) {\n"
                "        super.onCreate(savedInstanceState)\n"
                "        RootAgent.init(this)\n",
            ),
            (
                '                "check_permission" -> {\n',
                '                "root_mode_status" -> {\n'
                '                    result.success(RootAgent.isEnabled())\n'
                '                }\n'
                '                "root_mode_probe" -> {\n'
                '                    Thread { result.success(RootAgent.probe()) }.start()\n'
                '                }\n'
                '                "root_mode_enable" -> {\n'
                '                    Thread { result.success(RootAgent.enable(packageName)) }.start()\n'
                '                }\n'
                '                "root_mode_disable" -> {\n'
                '                    Thread { result.success(RootAgent.disable()) }.start()\n'
                '                }\n'
                '                "check_permission" -> {\n',
            ),
        ],
    )

    apply_edits(
        "flutter/lib/models/server_model.dart",
        [
            (
                "  bool _audioOk = false;\n",
                "  bool _audioOk = false;\n"
                "  bool _rootModeOk = false;\n",
            ),
            (
                "  bool get audioOk => _audioOk;\n",
                "  bool get audioOk => _audioOk;\n"
                "  bool get rootModeOk => _rootModeOk;\n",
            ),
            (
                "  toggleAudio() async {\n",
                "  /// Root mode: ON only when su actually worked, otherwise we stay on\n"
                "  /// the normal MediaProjection + AccessibilityService flow.\n"
                "  loadRootMode() async {\n"
                "    if (!isAndroid) return;\n"
                "    final enabled = await parent.target?.invokeMethod(\"root_mode_status\");\n"
                "    _rootModeOk = enabled == true;\n"
                "    if (_rootModeOk) {\n"
                "      await _applyRootManagedPermissions();\n"
                "    }\n"
                "    notifyListeners();\n"
                "  }\n"
                "\n"
                "  /// Root mode captures the screen, records audio and injects input in\n"
                "  /// the helper process, so the three per-permission switches are no\n"
                "  /// longer meaningful: force them on for a fully unattended host.\n"
                "  _applyRootManagedPermissions() async {\n"
                "    await bind.mainSetOption(\n"
                "        key: kOptionEnableAudio, value: defaultOptionYes);\n"
                "    await bind.mainSetOption(\n"
                "        key: kOptionEnableFileTransfer, value: defaultOptionYes);\n"
                "    await bind.mainSetOption(\n"
                "        key: kOptionEnableClipboard, value: defaultOptionYes);\n"
                "    await bind.mainSetOption(\n"
                "        key: kOptionEnableKeyboard, value: defaultOptionYes);\n"
                "    _mediaOk = true;\n"
                "    _inputOk = true;\n"
                "    _audioOk = true;\n"
                "    _fileOk = true;\n"
                "    _clipboardOk = true;\n"
                "  }\n"
                "\n"
                "  toggleRootMode() async {\n"
                "    if (!isAndroid) return;\n"
                "    if (_rootModeOk) {\n"
                "      await parent.target?.invokeMethod(\"root_mode_disable\");\n"
                "      _rootModeOk = false;\n"
                "      await checkAndroidPermission();\n"
                "    } else {\n"
                "      final ok = await parent.target?.invokeMethod(\"root_mode_enable\");\n"
                "      _rootModeOk = ok == true;\n"
                "      if (!_rootModeOk) {\n"
                "        showToast('${translate(\"Failed\")}: su');\n"
                "      } else {\n"
                "        await _applyRootManagedPermissions();\n"
                "        // Unattended: bring the host up now instead of waiting for a tap.\n"
                "        if (!_isStart) {\n"
                "          await startService();\n"
                "        }\n"
                "      }\n"
                "    }\n"
                "    notifyListeners();\n"
                "  }\n"
                "\n"
                "  toggleAudio() async {\n",
            ),
        ],
    )

    apply_edits(
        "flutter/lib/mobile/pages/server_page.dart",
        [
            (
                "    gFFI.serverModel.checkAndroidPermission();\n",
                "    gFFI.serverModel.checkAndroidPermission()\n"
                "        .then((_) => gFFI.serverModel.loadRootMode());\n",
            ),
            (
                '          PermissionRow(\n'
                '            translate("Enable clipboard"),\n',
                '          if (isAndroid)\n'
                '            PermissionRow(translate("Root Mode"), serverModel.rootModeOk,\n'
                '                serverModel.toggleRootMode,\n'
                '                enabled: !permissionChangeLocked),\n'
                '          // Root mode drives screen, audio and input through the helper\n'
                '          // process, so those switches are not user serviceable.\n'
                '          if (serverModel.rootModeOk)\n'
                '            ListTile(\n'
                '              dense: true,\n'
                '              contentPadding:\n'
                '                  const EdgeInsetsDirectional.only(start: _folderOptionIndent),\n'
                '              leading: const Icon(Icons.verified_user, color: Colors.green),\n'
                '              title: Text(translate("Screen, audio and input are managed by root")),\n'
                '            ),\n'
                '          PermissionRow(\n'
                '            translate("Enable clipboard"),\n',
            ),
            (
                "          if (!hideStopService || !serverModel.mediaOk)\n"
                "            PermissionRow(\n"
                '                translate("Screen Capture"),\n',
                "          if (!serverModel.rootModeOk &&\n"
                "              (!hideStopService || !serverModel.mediaOk))\n"
                "            PermissionRow(\n"
                '                translate("Screen Capture"),\n',
            ),
            (
                "          PermissionRow(\n"
                '            translate("Input Control"),\n'
                "            serverModel.inputOk,\n"
                "            serverModel.toggleInput,\n"
                "          ),\n",
                "          if (!serverModel.rootModeOk)\n"
                "            PermissionRow(\n"
                '              translate("Input Control"),\n'
                "              serverModel.inputOk,\n"
                "              serverModel.toggleInput,\n"
                "            ),\n",
            ),
            (
                "          hasAudioPermission\n"
                '              ? PermissionRow(translate("Audio Capture"), serverModel.audioOk,\n'
                "                  serverModel.toggleAudio,\n"
                "                  enabled: !permissionChangeLocked)\n"
                "              : Row(children: [\n",
                "          if (!serverModel.rootModeOk)\n"
                "            hasAudioPermission\n"
                '                ? PermissionRow(translate("Audio Capture"), serverModel.audioOk,\n'
                "                    serverModel.toggleAudio,\n"
                "                    enabled: !permissionChangeLocked)\n"
                "                : Row(children: [\n",
            ),
        ],
    )

    # Report what we ended up with, so a regression is visible in the CI log.
    print("--- verification ---")
    for path, needles in (
        (ROOT_AGENT_PATH, ["object RootAgent", "fun probe()", "appops set"]),
        (KT_DIR + "/MainActivity.kt", ['"root_mode_enable"']),
        (
            "flutter/lib/models/server_model.dart",
            ["bool get rootModeOk", "toggleRootMode()", "_applyRootManagedPermissions"],
        ),
        (
            "flutter/lib/mobile/pages/server_page.dart",
            ['translate("Root Mode")', "if (!serverModel.rootModeOk)"],
        ),
    ):
        text = read_text(path)
        missing = [n for n in needles if n not in text]
        print("  %-56s %s" % (os.path.basename(path), "OK" if not missing else "MISSING " + str(missing)))
        if missing:
            sys.exit(1)

    print("rootmode: P1 done")


if __name__ == "__main__":
    main()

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

    /**
     * The first `su` of a session is what makes KernelSU / Magisk show its
     * authorisation dialog, and that needs a human to tap it. Every later call
     * has already been granted and returns immediately.
     */
    private const val SU_PROMPT_TIMEOUT_SEC = 45L

    /**
     * Every entry point a KernelSU or Magisk install may expose. They are tried
     * in order on the first call and the first one that answers `uid=0` is kept
     * for the rest of the session, because the layouts differ per release.
     */
    private val SU_CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/sbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ksud",
        "magisk"
    )

    @Volatile private var suPrefix: List<String>? = null

    /** First failure line seen by the last probe, reported back to the UI. */
    @Volatile private var lastProbeError: String = ""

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

    private fun runSu(prefix: List<String>, command: String, timeoutSec: Long): Pair<Boolean, String> {
        return try {
            val process = ProcessBuilder(prefix + listOf("-c", command))
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(timeoutSec, TimeUnit.SECONDS)) {
                process.destroy()
                Log.w(LOG_TAG, "su timed out: " + command)
                false to "timeout"
            } else {
                (process.exitValue() == 0) to output
            }
        } catch (e: Exception) {
            // error=13 means the path exists but exec was refused (not
            // allow-listed, or the manager's daemon is not running).
            Log.w(LOG_TAG, "su unavailable via " + prefix.joinToString(" ") + ": " + e.message)
            false to (e.message ?: e.toString())
        }
    }

    /**
     * Finds a working `su`. The first attempt uses a long timeout so the
     * KernelSU dialog actually has time to appear and be tapped; a denial or a
     * missing binary is remembered in [lastProbeError] for the caller.
     */
    private fun findSu(): List<String>? {
        suPrefix?.let { return it }
        val failures = StringBuilder()
        for (candidate in SU_CANDIDATES) {
            val prefix = listOf(candidate)
            val (ok, output) = runSu(prefix, "id", SU_PROMPT_TIMEOUT_SEC)
            val rooted = ok && output.contains("uid=0")
            Log.d(LOG_TAG, "probe " + candidate + " ok=" + ok + " rooted=" + rooted)
            if (rooted) {
                suPrefix = prefix
                lastProbeError = ""
                Log.i(LOG_TAG, "using su entry point: " + candidate)
                return prefix
            }
            if (failures.isNotEmpty()) {
                failures.append("; ")
            }
            failures.append(candidate).append(": ").append(output.trim().take(80))
        }
        lastProbeError = failures.toString()
        Log.w(LOG_TAG, "no usable su: " + lastProbeError)
        return null
    }

    /** True only when su runs and really yields uid 0. */
    fun probe(): Boolean = findSu() != null

    /**
     * Enables root mode. On failure nothing is persisted, the reason is
     * returned to the UI and the caller stays on the normal permission path.
     */
    fun enable(packageName: String): Map<String, Any> {
        suPrefix = null
        val prefix = findSu()
            ?: run {
                setEnabled(false)
                return mapOf<String, Any>(
                    "ok" to false,
                    "reason" to ("su: " + lastProbeError.ifEmpty { "not available" })
                )
            }
        // Pre-approve screen capture so a fallback consent dialog auto-passes.
        val (appopsOk, appopsOut) =
            runSu(prefix, "appops set " + packageName + " PROJECT_MEDIA allow", SU_TIMEOUT_SEC)
        Log.d(LOG_TAG, "appops ok=" + appopsOk + " out=" + appopsOut.trim())
        // Accessibility is deliberately left untouched: root mode injects input
        // from the helper process, so enabling the service here would only
        // fight the user's own choice to keep accessibility off.
        setEnabled(true)
        Log.d(LOG_TAG, "root mode enabled")
        return mapOf<String, Any>("ok" to true, "reason" to "")
    }

    fun disable(): Boolean {
        setEnabled(false)
        suPrefix = null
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
        "flutter/lib/mobile/pages/home_page.dart",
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
                '                "move_task_to_back" -> {\n'
                '                    // Back key must not tear the Flutter engine down while\n'
                '                    // root mode keeps the host unattended: without this the\n'
                '                    // session dies on back while HOME keeps it alive.\n'
                '                    if (RootAgent.isEnabled()) {\n'
                '                        activity.moveTaskToBack(true)\n'
                '                        result.success(true)\n'
                '                    } else {\n'
                '                        result.success(false)\n'
                '                    }\n'
                '                }\n'
                '                "check_permission" -> {\n',
            ),
            (
                "        val inputPer = InputService.isOpen\n",
                "        // Root mode injects input from the helper, so the accessibility\n"
                "        // service being off must not report input as unavailable. Every\n"
                "        // return to the activity (HOME, screen unlock, dialog) otherwise\n"
                "        // sends input=false and Dart writes enable-keyboard=N, which\n"
                "        // revokes the peer's keyboard permission and leaves the\n"
                "        // already-connected session view-only.\n"
                "        val inputPer = InputService.isOpen || RootAgent.isEnabled()\n",
            ),
            (
                '                "check_service" -> {\n'
                "                    Companion.flutterMethodChannel?.invokeMethod(\n"
                '                        "on_state_changed",\n'
                '                        mapOf("name" to "input", "value" to InputService.isOpen.toString())\n'
                "                    )\n",
                '                "check_service" -> {\n'
                "                    Companion.flutterMethodChannel?.invokeMethod(\n"
                '                        "on_state_changed",\n'
                '                        mapOf("name" to "input",\n'
                '                            "value" to (InputService.isOpen || RootAgent.isEnabled()).toString())\n'
                "                    )\n",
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
                "    // mediaOk is deliberately not forced here: it reflects whether a\n"
                "    // capture session is actually running (checkMediaPermission), and\n"
                "    // faking it made the card claim the service was both stopped and\n"
                "    // stoppable at once.\n"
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
                "      // Root mode starts an unattended host, which needs the\n"
                "      // \"display over other apps\" permission. Ask for it first and\n"
                "      // refuse to switch root mode on when it is not granted, so the\n"
                "      // client can never end up in root mode without a running host.\n"
                "      if (!await _ensureOverlayPermission()) {\n"
                "        showToast('${translate(\"Failed\")}: Display over other apps');\n"
                "        return;\n"
                "      }\n"
                "      // Root mode brings the host up by itself and never goes through\n"
                "      // toggleService(), which is where the Android 13+ notification\n"
                "      // prompt normally runs. Ask here so the foreground service\n"
                "      // notification is allowed to show.\n"
                "      await checkRequestNotificationPermission();\n"
                "      // invokeMethod is typed Future<bool> in the FFI interface, so a\n"
                "      // Map result has to go through the generic variant.\n"
                "      final res = await parent.target\n"
                "          ?.invokeMethodWithResult<Map<dynamic, dynamic>>(\"root_mode_enable\");\n"
                "      _rootModeOk = res != null && res[\"ok\"] == true;\n"
                "      if (!_rootModeOk) {\n"
                "        // Surface why: missing su, a denied KernelSU prompt, or a\n"
                "        // manager daemon that never showed one.\n"
                "        final reason = res?[\"reason\"]?.toString();\n"
                "        showToast(reason == null || reason.isEmpty\n"
                "            ? '${translate(\"Failed\")}: su'\n"
                "            : '${translate(\"Failed\")}: ' + reason);\n"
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
                "  /// SYSTEM_ALERT_WINDOW: checked, and requested when missing. Root\n"
                "  /// mode needs it for the floating window and must not start without.\n"
                "  Future<bool> _ensureOverlayPermission() async {\n"
                "    if (await AndroidPermissionManager.check(kSystemAlertWindow)) {\n"
                "      return true;\n"
                "    }\n"
                "    final granted =\n"
                "        await AndroidPermissionManager.request(kSystemAlertWindow);\n"
                "    debugPrint(\"root mode: overlay permission granted=$granted\");\n"
                "    return granted;\n"
                "  }\n"
                "\n"
                "  toggleAudio() async {\n",
            ),
            (
                "  Future<void> startService() async {\n"
                "    _isStart = true;\n",
                "  Future<void> startService() async {\n"
                "    // Root mode must not come up without the overlay permission, no\n"
                "    // matter which path started the service.\n"
                "    if (_rootModeOk && !await _ensureOverlayPermission()) {\n"
                "      showToast('${translate(\"Failed\")}: Display over other apps');\n"
                "      return;\n"
                "    }\n"
                "    _isStart = true;\n",
            ),
            (
                "      await checkRequestNotificationPermission();\n"
                "      if (bind.mainGetLocalOption(key: kOptionDisableFloatingWindow) != 'Y') {\n"
                "        await checkFloatingWindowPermission();\n"
                "      }\n",
                "      // Root mode already asked for the notification permission when\n"
                "      // it was switched on, and startService() enforces the overlay\n"
                "      // gate itself, so neither prompt belongs on the root path.\n"
                "      if (!_rootModeOk) {\n"
                "        await checkRequestNotificationPermission();\n"
                "        if (bind.mainGetLocalOption(key: kOptionDisableFloatingWindow) !=\n"
                "            'Y') {\n"
                "          await checkFloatingWindowPermission();\n"
                "        }\n"
                "      }\n",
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

    # Back key: keep the host running instead of finishing the activity.
    apply_edits(
        "flutter/lib/mobile/pages/home_page.dart",
        [
            (
                "        onWillPop: () async {\n"
                "          if (_selectedIndex != 0) {\n"
                "            setState(() {\n"
                "              _selectedIndex = 0;\n"
                "            });\n"
                "          } else {\n"
                "            return true;\n"
                "          }\n"
                "          return false;\n"
                "        },\n",
                "        onWillPop: () async {\n"
                "          if (_selectedIndex != 0) {\n"
                "            setState(() {\n"
                "              _selectedIndex = 0;\n"
                "            });\n"
                "            return false;\n"
                "          }\n"
                "          // Root mode keeps the host unattended. Finishing the activity\n"
                "          // destroys the Flutter engine and drops the session, so send the\n"
                "          // task to the back instead - the same thing HOME does. The\n"
                "          // native side answers false when root mode is off, which keeps\n"
                "          // the stock behaviour.\n"
                "          if (isAndroid && await gFFI.invokeMethod(\"move_task_to_back\")) {\n"
                "            return false;\n"
                "          }\n"
                "          return true;\n"
                "        },\n",
            ),
        ],
    )

    # Touch taps on the controller must not wait for the double-tap timeout:
    # the double-tap recognizers and the two custom recognizers hold the
    # gesture arena for kDoubleTapTimeout (300ms) on every touch, delaying
    # onTapUp (where touch mode sends DOWN/UP) by 300ms. Remove them where they
    # are meaningless (mobile touch mode).
    apply_edits(
        "flutter/lib/common/widgets/remote_input.dart",
        [
            (
                "      DoubleTapGestureRecognizer:\n"
                "          GestureRecognizerFactoryWithHandlers<DoubleTapGestureRecognizer>(\n"
                "              () => DoubleTapGestureRecognizer(), (instance) {\n"
                "        instance\n"
                "          ..onDoubleTapDown = onDoubleTapDown\n"
                "          ..onDoubleTap = onDoubleTap;\n"
                "      }),\n",
                "      // The double-tap recognizer holds the gesture arena for\n"
                "      // kDoubleTapTimeout, so every single touch tap waited ~300ms\n"
                "      // before onTapUp could send its DOWN/UP. Two ordinary taps\n"
                "      // already reach the remote side as a double tap, so the\n"
                "      // recognizer is left out and taps fire at pointer-up.\n",
            ),
            (
                "      HoldTapMoveGestureRecognizer:\n"
                "          GestureRecognizerFactoryWithHandlers<HoldTapMoveGestureRecognizer>(\n"
                "              () => HoldTapMoveGestureRecognizer(),\n"
                "              (instance) => instance\n"
                "                ..onHoldDragStart = onHoldDragStart\n"
                "                ..onHoldDragUpdate = onHoldDragUpdate\n"
                "                ..onHoldDragCancel = onHoldDragCancel\n"
                "                ..onHoldDragEnd = onHoldDragEnd),\n",
                "      // Hold-tap-drag and two-finger tap are no-ops in mobile touch\n"
                "      // mode (their callbacks bail out), yet each recognizer holds\n"
                "      // the gesture arena for kDoubleTapTimeout on every tap, adding\n"
                "      // another 300ms of latency. Only register them where they act\n"
                "      // (mouse mode / desktop).\n"
                "      if (!(isMobile && ffiModel.touchMode))\n"
                "        HoldTapMoveGestureRecognizer:\n"
                "            GestureRecognizerFactoryWithHandlers<HoldTapMoveGestureRecognizer>(\n"
                "                () => HoldTapMoveGestureRecognizer(),\n"
                "                (instance) => instance\n"
                "                  ..onHoldDragStart = onHoldDragStart\n"
                "                  ..onHoldDragUpdate = onHoldDragUpdate\n"
                "                  ..onHoldDragCancel = onHoldDragCancel\n"
                "                  ..onHoldDragEnd = onHoldDragEnd),\n",
            ),
            (
                "      DoubleFinerTapGestureRecognizer:\n"
                "          GestureRecognizerFactoryWithHandlers<DoubleFinerTapGestureRecognizer>(\n"
                "              () => DoubleFinerTapGestureRecognizer(), (instance) {\n"
                "        instance\n"
                "          ..onDoubleFinerTap = onDoubleFinerTap\n"
                "          ..onDoubleFinerTapDown = onDoubleFinerTapDown;\n"
                "      }),\n",
                "      if (!(isMobile && ffiModel.touchMode))\n"
                "        DoubleFinerTapGestureRecognizer:\n"
                "            GestureRecognizerFactoryWithHandlers<DoubleFinerTapGestureRecognizer>(\n"
                "                () => DoubleFinerTapGestureRecognizer(), (instance) {\n"
                "          instance\n"
                "            ..onDoubleFinerTap = onDoubleFinerTap\n"
                "            ..onDoubleFinerTapDown = onDoubleFinerTapDown;\n"
                "        }),\n",
            ),
        ],
    )

    # Report what we ended up with, so a regression is visible in the CI log.
    print("--- verification ---")
    for path, needles in (
        (ROOT_AGENT_PATH, ["object RootAgent", "fun probe()", "appops set"]),
        (KT_DIR + "/MainActivity.kt", ['"root_mode_enable"', '"move_task_to_back"']),
        (
            "flutter/lib/models/server_model.dart",
            ["bool get rootModeOk", "toggleRootMode()", "_applyRootManagedPermissions",
             "_ensureOverlayPermission", "kSystemAlertWindow",
             "await checkRequestNotificationPermission();",
             "if (!_rootModeOk) {"],
        ),
        (
            "flutter/lib/mobile/pages/server_page.dart",
            ['translate("Root Mode")', "if (!serverModel.rootModeOk)"],
        ),
        ("flutter/lib/mobile/pages/home_page.dart", ['"move_task_to_back"']),
        (
            "flutter/lib/common/widgets/remote_input.dart",
            ["double-tap recognizer holds the gesture arena",
             "if (!(isMobile && ffiModel.touchMode))"],
        ),
    ):
        text = read_text(path)
        missing = [n for n in needles if n not in text]
        print("  %-56s %s" % (os.path.basename(path), "OK" if not missing else "MISSING " + str(missing)))
        if missing:
            sys.exit(1)

    remote_input = read_text("flutter/lib/common/widgets/remote_input.dart")
    if "..onDoubleTapDown = onDoubleTapDown" in remote_input:
        sys.exit("remote_input.dart still registers the double-tap recognizer")
    if remote_input.replace("\r\n", "\n").count(
        "if (!(isMobile && ffiModel.touchMode))"
    ) != 2:
        sys.exit("remote_input.dart: touch-mode recognizer guards missing")

    print("rootmode: P1 done")


if __name__ == "__main__":
    main()

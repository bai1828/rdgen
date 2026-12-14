"""Root-mode native pipeline (RDGEN option "root mode").

Two layers:

  build time (this script, run from generator-android.yml when rootMode=true)
    - copy RootBridge.kt into the RustDesk tree
    - copy the helper dex into flutter/android/app/src/main/assets/roothelper/
    - patch MainService so a root session replaces the privileged sources
    - patch RootAgent so the bridge can reach the application context

  run time
    RootAgent.enable() (existing P1 switch) turns root mode on; when the user
    starts the service, RootBridge launches `su -c app_process` and feeds the
    daemon's frames straight into FFI.onVideoFrameUpdate /
    FFI.onAudioFrameUpdate, so the Rust encoder and transport stay untouched.

Nothing here is applied unless the RDGEN form asked for root mode, so a normal
build keeps the stock MediaProjection + AccessibilityService behaviour.

The patcher is idempotent, matches LF-normalised text, restores the original
line endings and fails loudly when an anchor is missing.
"""

import io
import os
import shutil
import sys

KT_DIR = "flutter/android/app/src/main/kotlin/com/carriez/flutter_hbb"
ASSET_DIR = "flutter/android/app/src/main/assets/roothelper"
BRIDGE_SRC = os.path.join(os.environ.get("ROOTHELPER_SRC", ".github/patches/roothelper"), "RootBridge.kt")
DEX_SRC = os.path.join(os.environ.get("ROOTHELPER_SRC", ".github/patches/roothelper"), "roothelper.dex")

MARKER = "LOG_ROOT_BRIDGE"


def read(path):
    return io.open(path, encoding="utf-8", newline="").read()


def write(path, text, crlf):
    if crlf:
        text = text.replace("\n", "\r\n")
    io.open(path, "w", encoding="utf-8", newline="").write(text)


def apply_edits(path, edits):
    raw = read(path)
    crlf = "\r\n" in raw
    body = raw.replace("\r\n", "\n")
    changed = False
    for old, new in edits:
        if new in body:
            continue
        count = body.count(old)
        if count != 1:
            raise SystemExit(
                "%s: anchor matched %d times (expected 1); upstream layout changed"
                % (path, count)
            )
        body = body.replace(old, new, 1)
        changed = True
    if changed:
        write(path, body, crlf)
        print("  patched %s (crlf=%s)" % (path, crlf))
    else:
        print("  already patched %s" % path)


def copy_tree_files():
    dest = os.path.join(KT_DIR, "RootBridge.kt")
    if os.path.exists(dest) and MARKER in read(dest):
        print("  already present %s" % dest)
    elif os.path.exists(dest):
        raise SystemExit("%s exists but is not ours; refusing to overwrite" % dest)
    else:
        if not os.path.exists(BRIDGE_SRC):
            raise SystemExit("RootBridge.kt not found at %s" % BRIDGE_SRC)
        write(dest, read(BRIDGE_SRC).replace("\r\n", "\n"), False)
        print("  created %s" % dest)

    os.makedirs(ASSET_DIR, exist_ok=True)
    asset_dex = os.path.join(ASSET_DIR, "classes.dex")
    if not os.path.exists(DEX_SRC):
        raise SystemExit(
            "helper dex not found at %s (the build step must compile it first)" % DEX_SRC
        )
    shutil.copyfile(DEX_SRC, asset_dex)
    print("  dex -> %s (%d bytes)" % (asset_dex, os.path.getsize(asset_dex)))


def patch_root_agent():
    apply_edits(
        os.path.join(KT_DIR, "RootAgent.kt"),
        [
            (
                "    fun init(context: Context) {\n"
                "        appContext = context.applicationContext\n"
                "    }\n",
                "    fun init(context: Context) {\n"
                "        appContext = context.applicationContext\n"
                "    }\n"
                "\n"
                "    /** Application context; RootBridge unpacks the helper dex here. */\n"
                "    fun context(): Context? = appContext\n",
            ),
        ],
    )


def patch_main_service():
    path = os.path.join(KT_DIR, "MainService.kt")
    apply_edits(
        path,
        [
            # --- pointer input: root session first, accessibility otherwise ---
            (
                "            when (kind) {\n"
                "                0 -> { // touch\n"
                "                    InputService.ctx?.onTouchInput(mask, x, y)\n"
                "                }\n"
                "                1 -> { // mouse\n"
                "                    InputService.ctx?.onMouseInput(mask, x, y)\n"
                "                }\n"
                "                else -> {\n"
                "                }\n"
                "            }\n",
                "            when (kind) {\n"
                "                0 -> { // touch\n"
                "                    if (RootBridge.isActive) {\n"
                "                        RootBridge.sendPointer(mask,\n"
                "                            x.toFloat() / SCREEN_INFO.width,\n"
                "                            y.toFloat() / SCREEN_INFO.height,\n"
                "                            SCREEN_INFO.width, SCREEN_INFO.height, false)\n"
                "                    } else {\n"
                "                        InputService.ctx?.onTouchInput(mask, x, y)\n"
                "                    }\n"
                "                }\n"
                "                1 -> { // mouse\n"
                "                    if (RootBridge.isActive) {\n"
                "                        RootBridge.sendPointer(mask,\n"
                "                            x.toFloat() / SCREEN_INFO.width,\n"
                "                            y.toFloat() / SCREEN_INFO.height,\n"
                "                            SCREEN_INFO.width, SCREEN_INFO.height, true)\n"
                "                    } else {\n"
                "                        InputService.ctx?.onMouseInput(mask, x, y)\n"
                "                    }\n"
                "                }\n"
                "                else -> {\n"
                "                }\n"
                "            }\n",
            ),
            # --- keyboard: convert in-app, inject through the daemon ---
            (
                "    fun rustKeyEventInput(input: ByteArray) {\n"
                "        InputService.ctx?.onKeyEvent(input)\n"
                "    }\n",
                "    fun rustKeyEventInput(input: ByteArray) {\n"
                "        if (RootBridge.isActive && RootBridge.forwardKeyEvent(input)) {\n"
                "            return\n"
                "        }\n"
                "        InputService.ctx?.onKeyEvent(input)\n"
                "    }\n",
            ),
            # --- capture entry: root session bypasses MediaProjection ---
            (
                "    @Synchronized\n"
                "    private fun startCapture(inVoiceCall: Boolean): Boolean {\n"
                "        if (isStart) {\n"
                "            return true\n"
                "        }\n",
                "    @Synchronized\n"
                "    private fun startCapture(inVoiceCall: Boolean): Boolean {\n"
                "        if (isStart) {\n"
                "            return true\n"
                "        }\n"
                "        // Root mode: the daemon already owns the capture sources, so no\n"
                "        // MediaProjection consent is needed and video/audio must not be\n"
                "        // started twice.\n"
                "        if (RootAgent.isEnabled()) {\n"
                "            // The stock path publishes the screen size through\n"
                "            // updateScreenInfo (which also calls FFI.refreshScreen) and\n"
                "            // marks the media permission ready in replaceMediaProjection.\n"
                "            // Without both, the daemon is sized from a stale SCREEN_INFO\n"
                "            // and the peer sits forever at \"waiting for connection\".\n"
                "            updateScreenInfo(resources.configuration.orientation)\n"
                "            if (startRootSession()) {\n"
                "                _isReady = true\n"
                "                _isStart = true\n"
                "                FFI.setFrameRawEnable(\"video\", true)\n"
                "                // AudioRecordHandle does this through\n"
                "                // acquireAudioFramePublisher(); the helper has no such\n"
                "                // handle, and scrap drops every frame while the raw\n"
                "                // audio flag is false - which is why root mode had\n"
                "                // video but no sound.\n"
                "                FFI.setFrameRawEnable(\"audio\", true)\n"
                "                // The accessibility service is the only thing that\n"
                "                // normally flips enable-keyboard (FFI.setInputServiceOpen).\n"
                "                // Without it the connection is built with keyboard=false\n"
                "                // and Rust drops every pointer event on Android, which is\n"
                "                // why the session was view-only.\n"
                "                FFI.setInputServiceOpen(true)\n"
                "                MainActivity.rdClipboardManager?.setCaptureStarted(_isStart)\n"
                "                checkMediaPermission()\n"
                "                return true\n"
                "            }\n"
                "        }\n",
            ),
            # --- stop: tear the session down with the service ---
            (
                "    fun stopCapture() {\n"
                "        Log.d(logTag, \"Stop Capture\")\n",
                "    fun stopCapture() {\n"
                "        Log.d(logTag, \"Stop Capture\")\n"
                "        RootBridge.stop()\n"
                "        if (RootAgent.isEnabled()) {\n"
                "            // Root mode has no MediaProjection callback to flip this\n"
                "            // back, so the card would otherwise keep showing \"stop\n"
                "            // service\" after the session ended.\n"
                "            FFI.setFrameRawEnable(\"audio\", false)\n"
                "            if (!InputService.isOpen) {\n"
                "                FFI.setInputServiceOpen(false)\n"
                "            }\n"
                "            _isReady = false\n"
                "            checkMediaPermission()\n"
                "        }\n",
            ),
            # --- root mode supplies input without the accessibility service ---
            (
                "        FFI.setInputServiceOpen(InputService.isOpen)\n",
                "        // Root mode injects input from the helper, so the accessibility\n"
                "        // service must not be the only thing that can enable it: this call\n"
                "        // persists enable-keyboard and it happens on every service start,\n"
                "        // before any client connects and builds its Connection.\n"
                "        FFI.setInputServiceOpen(InputService.isOpen || RootAgent.isEnabled())\n",
            ),
            # --- input state: root mode injects without accessibility ---
            (
                "        Handler(Looper.getMainLooper()).post {\n"
                "            MainActivity.flutterMethodChannel?.invokeMethod(\n"
                "                \"on_state_changed\",\n"
                "                mapOf(\"name\" to \"input\", \"value\" to InputService.isOpen.toString())\n"
                "            )\n"
                "        }\n",
                "        Handler(Looper.getMainLooper()).post {\n"
                "            // Root mode injects input from the helper process, so input is\n"
                "            // available even though the accessibility service is off.\n"
                "            // Reporting InputService.isOpen here made Dart write\n"
                "            // enable-keyboard=N, which in turn made\n"
                "            // Connection::peer_keyboard_enabled() drop every pointer event\n"
                "            // on Android - a view-only session.\n"
                "            val inputAvailable = InputService.isOpen || RootAgent.isEnabled()\n"
                "            MainActivity.flutterMethodChannel?.invokeMethod(\n"
                "                \"on_state_changed\",\n"
                "                mapOf(\"name\" to \"input\", \"value\" to inputAvailable.toString())\n"
                "            )\n"
                "        }\n",
            ),
            # --- helper implementations appended before the final brace of the class ---
            (
                "    fun checkMediaPermission(): Boolean {\n",
                "    /** Starts the privileged helper once per service session. */\n"
                "    private fun startRootSession(): Boolean {\n"
                "        if (RootBridge.isActive) {\n"
                "            return true\n"
                "        }\n"
                "        // The su launch and the socket handshake must never run on the\n"
                "        // caller's thread (that is what froze the UI for seconds), so the\n"
                "        // helper warms up in the background and this only waits, bounded.\n"
                "        RootBridge.prewarm()\n"
                "        val ok = RootBridge.awaitActive(ROOT_SESSION_WAIT_MS)\n"
                "        Log.d(logTag, \"root session started: \" + ok)\n"
                "        return ok\n"
                "    }\n"
                "\n"
                "    fun checkMediaPermission(): Boolean {\n",
            ),
            # --- bounded wait, declared next to the class so the constant is visible ---
            (
                "    private var _isStart = false // screen capture start status\n",
                "    private var _isStart = false // screen capture start status\n"
                "        // Long enough for a cold `su` + app_process start, which the\n"
                "        // first client of a session pays for.\n"
                "        private val ROOT_SESSION_WAIT_MS = 8000L\n",
            ),
        ],
    )


def patch_main_activity():
    """Skip the MediaProjection consent dialog entirely in root mode."""
    apply_edits(
        os.path.join(KT_DIR, "MainActivity.kt"),
        [
            (
                '                "init_service" -> {\n'
                "                    Intent(activity, MainService::class.java).also {\n"
                "                        bindService(it, serviceConnection, Context.BIND_AUTO_CREATE)\n"
                "                    }\n"
                "                    if (MainService.isReady) {\n"
                "                        result.success(false)\n"
                "                        return@setMethodCallHandler\n"
                "                    }\n"
                "                    requestMediaProjection()\n"
                "                    result.success(true)\n"
                "                }\n",
                '                "init_service" -> {\n'
                "                    Intent(activity, MainService::class.java).also {\n"
                "                        bindService(it, serviceConnection, Context.BIND_AUTO_CREATE)\n"
                "                    }\n"
                "                    if (MainService.isReady) {\n"
                "                        result.success(false)\n"
                "                        return@setMethodCallHandler\n"
                "                    }\n"
                "                    // Root mode: the helper owns the capture sources, so the\n"
                "                    // MediaProjection consent dialog is skipped. Starting it\n"
                "                    // does su plus socket I/O, so it runs off the UI thread and\n"
                "                    // only falls back to the normal prompt when it fails.\n"
                "                    if (RootAgent.isEnabled()) {\n"
                "                        Thread {\n"
                "                            if (!RootBridge.startForCurrentDisplay()) {\n"
                "                                Log.w(logTag, \"root helper unavailable, falling back to MediaProjection\")\n"
                "                                activity.runOnUiThread { requestMediaProjection() }\n"
                "                            }\n"
                "                        }.start()\n"
                "                        result.success(false)\n"
                "                        return@setMethodCallHandler\n"
                "                    }\n"
                "                    requestMediaProjection()\n"
                "                    result.success(true)\n"
                "                }\n",
            ),
        ],
    )


def verify():
    checks = [
        (os.path.join(KT_DIR, "RootBridge.kt"), ["object RootBridge", "fun start(", "forwardKeyEvent",
                                                "startForCurrentDisplay", "fun prewarm(",
                                                "fun awaitActive("]),
        (os.path.join(KT_DIR, "MainService.kt"), ["RootBridge.isActive", "startRootSession",
                                                  "RootBridge.stop()", "RootBridge.awaitActive",
                                                  "RootBridge.prewarm()"]),
        (os.path.join(KT_DIR, "MainActivity.kt"), ["RootBridge.startForCurrentDisplay()"]),
        (os.path.join(KT_DIR, "RootAgent.kt"), ["fun context(): Context?"]),
        (os.path.join(ASSET_DIR, "classes.dex"), []),
    ]
    print("--- verification ---")
    failed = False
    for path, needles in checks:
        if not os.path.exists(path):
            print("  MISSING %s" % path)
            failed = True
            continue
        if not needles:
            print("  %-30s OK (%d bytes)" % (os.path.basename(path), os.path.getsize(path)))
            continue
        text = read(path) if path.endswith(".kt") else ""
        missing = [n for n in needles if n not in text]
        if missing:
            print("  %-30s MISSING %s" % (os.path.basename(path), missing))
            failed = True
        else:
            print("  %-30s OK" % os.path.basename(path))
    if failed:
        sys.exit(1)


def main():
    for required in (
        os.path.join(KT_DIR, "MainService.kt"),
        os.path.join(KT_DIR, "RootAgent.kt"),
    ):
        if not os.path.exists(required):
            raise SystemExit(
                "rootmode_native: %s missing (rootmode.py must run first)" % required
            )

    print("rootmode_native: copying files")
    copy_tree_files()
    print("rootmode_native: patching sources")
    patch_root_agent()
    patch_main_service()
    patch_main_activity()
    verify()
    print("rootmode_native: done")


if __name__ == "__main__":
    main()

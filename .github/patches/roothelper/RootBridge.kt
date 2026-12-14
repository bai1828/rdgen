package com.carriez.flutter_hbb

import android.content.Context
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import ffi.FFI
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * App-side client for the root helper daemon.
 *
 * When Root Mode is on, the privileged capture pipeline cannot live in this
 * process (uid stays non-root even after `su`), so a helper is started with
 * `su -c app_process` and this class feeds its output into the exact same FFI
 * entry points the normal pipeline uses:
 *
 *   daemon video frames -> FFI.onVideoFrameUpdate
 *   daemon audio chunks -> FFI.onAudioFrameUpdate
 *   input events        -> daemon (injected with INJECT_EVENTS)
 *
 * The Rust encoder/transport is untouched, so turning Root Mode off restores
 * the MediaProjection + AccessibilityService path with no other change.
 */
object RootBridge {
    private const val TAG = "LOG_ROOT_BRIDGE"
    private const val PROTOCOL_VERSION = 1
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val HANDSHAKE_TIMEOUT_MS = 4000

    // Byte frame/command tags. Plain vals, not const: `.code.toByte()` is not a
    // compile-time constant expression.
    private val MSG_VIDEO = 'V'.code.toByte()
    private val MSG_AUDIO = 'A'.code.toByte()
    private val MSG_READY = 'R'.code.toByte()
    private val MSG_ERROR = 'E'.code.toByte()
    private val MSG_STOP = 'S'.code.toByte()

    private val CMD_TOUCH = 'T'.code.toByte()
    private val CMD_MOUSE = 'M'.code.toByte()
    private val CMD_KEY = 'K'.code.toByte()
    private val CMD_QUIT = 'Q'.code.toByte()

    @Volatile private var socket: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null
    private var token: String? = null
    private var port: Int = 0

    /** True when a daemon session is established and streaming. */
    @Volatile var isActive: Boolean = false
        private set

    /**
     * Starts the daemon and connects to it. Returns true only when the helper
     * handshake succeeded, so callers can fall back otherwise.
     *
     * @param dexPath absolute path of the helper dex inside the app sandbox
     * @param width   capture width in pixels
     * @param height  capture height in pixels
     * @param dpi     capture density
     */
    fun start(dexPath: String, width: Int, height: Int, dpi: Int): Boolean {
        if (isActive) {
            Log.d(TAG, "already active")
            return true
        }
        if (!RootAgent.isEnabled()) {
            Log.w(TAG, "root mode is off, not starting daemon")
            return false
        }
        val localPort = 39000 + SecureRandom().nextInt(1000)
        val localToken = randomToken()
        token = localToken
        port = localPort

        val cmd = "CLASSPATH=$dexPath app_process /system/bin " +
                "com.carriez.roothelper.RootHelperDaemon " +
                "--serve $localPort $localToken $width $height $dpi"
        Log.i(TAG, "launching daemon: $cmd")

        return try {
            process = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            // Drain the helper's stdout so its pipe never fills up.
            thread(isDaemon = true, name = "rd-root-daemon-out") {
                try {
                    process?.inputStream?.bufferedReader()?.forEachLine { line ->
                        Log.d(TAG, "daemon: $line")
                    }
                } catch (ignored: Exception) {
                }
            }
            if (!connect()) {
                Log.e(TAG, "connect failed")
                stop()
                false
            } else {
                running.set(true)
                isActive = true
                readerThread = thread(isDaemon = true, name = "rd-root-reader") { pump() }
                Log.i(TAG, "daemon session active on port $localPort")
                true
            }
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            stop()
            false
        }
    }

    fun stop() {
        Log.i(TAG, "stopping")
        isActive = false
        running.set(false)
        try {
            out?.let {
                synchronized(it) {
                    it.writeByte(CMD_QUIT.toInt())
                    it.writeInt(0)
                    it.flush()
                }
            }
        } catch (ignored: Exception) {
        }
        try {
            socket?.close()
        } catch (ignored: Exception) {
        }
        socket = null
        out = null
        try {
            readerThread?.join(1000)
        } catch (ignored: Exception) {
        }
        readerThread = null
        try {
            process?.destroy()
        } catch (ignored: Exception) {
        }
        process = null
    }

    // --------------------------------------------------------------- input --

    /** @param mask MotionEvent action mask, x/y normalised to 0..1 */
    fun sendPointer(mask: Int, x: Float, y: Float, screenW: Int, screenH: Int, mouse: Boolean) {
        val payload = ByteBuffer.allocate(20)
        payload.putInt(mask)
        payload.putFloat(x)
        payload.putFloat(y)
        payload.putInt(screenW)
        payload.putInt(screenH)
        sendCommand(if (mouse) CMD_MOUSE else CMD_TOUCH, payload.array())
    }

    fun sendKey(action: Int, keyCode: Int, metaState: Int) {
        val payload = ByteBuffer.allocate(12)
        payload.putInt(action)
        payload.putInt(keyCode)
        payload.putInt(metaState)
        sendCommand(CMD_KEY, payload.array())
    }

    /**
     * Converts RustDesk's protobuf KeyEvent into a plain Android key event here,
     * in the app process where the protobuf classes live, then hands the daemon
     * three integers. Text-commit (IME) events have no injectable key code, so
     * they are skipped and the accessibility path still handles them when the
     * service is available.
     */
    fun forwardKeyEvent(data: ByteArray): Boolean {
        return try {
            val proto = hbb.MessageOuterClass.KeyEvent.parseFrom(data)
            // KeyEventConverter lives in package hbb, not in this one.
            val keyEvent: android.view.KeyEvent? =
                hbb.KeyEventConverter.toAndroidKeyEvent(proto)
            if (keyEvent == null) {
                Log.d(TAG, "key event has no android equivalent, skipped")
                false
            } else {
                sendKey(keyEvent.action, keyEvent.keyCode, keyEvent.metaState)
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "forwardKeyEvent failed: $e")
            false
        }
    }

    /**
     * Reads the real display size. The daemon runs as root and mirrors the
     * physical display, so the app must ask for the same dimensions the stock
     * pipeline would have used.
     */
    private fun screenSize(): Triple<Int, Int, Int> {
        val ctx = RootAgent.context()
        val fallbackDpi = 320
        if (ctx == null) {
            return Triple(720, 1280, fallbackDpi)
        }
        return try {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            var w: Int
            var h: Int
            var dpi: Int
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                val bounds = wm.maximumWindowMetrics.bounds
                w = bounds.width()
                h = bounds.height()
                dpi = ctx.resources.configuration.densityDpi
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                w = dm.widthPixels
                h = dm.heightPixels
                dpi = dm.densityDpi
            }
            Log.i(TAG, "display ${w}x${h} @${dpi}dpi")
            Triple(w, h, dpi)
        } catch (e: Exception) {
            Log.w(TAG, "screenSize failed, using fallback", e)
            Triple(720, 1280, fallbackDpi)
        }
    }

    /**
     * Starts a root session sized to the current display. Used by
     * MainService before it would otherwise ask for MediaProjection.
     */
    fun startForCurrentDisplay(): Boolean {
        if (isActive) {
            return true
        }
        if (!RootAgent.isEnabled()) {
            return false
        }
        val dex = ensureDexExtracted() ?: return false
        val (w, h, dpi) = screenSize()
        return start(dex, w, h, dpi)
    }

    private fun sendCommand(type: Byte, payload: ByteArray) {
        val o = out ?: return
        try {
            synchronized(o) {
                o.writeByte(type.toInt())
                o.writeInt(payload.size)
                o.write(payload)
                o.flush()
            }
        } catch (e: Exception) {
            Log.w(TAG, "sendCommand failed: $e")
            isActive = false
            running.set(false)
        }
    }

    // ------------------------------------------------------------- plumbing --

    private fun connect(): Boolean {
        val deadline = System.currentTimeMillis() + 10000
        while (System.currentTimeMillis() < deadline) {
            try {
                val s = Socket()
                s.tcpNoDelay = true
                s.connect(InetSocketAddress("127.0.0.1", port), CONNECT_TIMEOUT_MS)
                s.soTimeout = HANDSHAKE_TIMEOUT_MS
                val o = DataOutputStream(s.getOutputStream())
                val i = DataInputStream(s.getInputStream())
                o.writeInt(PROTOCOL_VERSION)
                val tokenBytes = (token ?: "").toByteArray(Charsets.UTF_8)
                o.writeInt(tokenBytes.size)
                o.write(tokenBytes)
                o.flush()

                val type = i.readByte()
                val len = i.readInt()
                if (type != MSG_READY || len != 4) {
                    Log.e(TAG, "unexpected handshake reply type=${type.toInt()} len=$len")
                    s.close()
                    return false
                }
                val version = i.readInt()
                if (version != PROTOCOL_VERSION) {
                    Log.e(TAG, "protocol mismatch daemon=$version")
                    s.close()
                    return false
                }
                s.soTimeout = 0
                socket = s
                out = o
                return true
            } catch (e: Exception) {
                Log.d(TAG, "connect retry: $e")
                Thread.sleep(300)
            }
        }
        return false
    }

    private var videoDirect: ByteBuffer? = null
    private var audioDirect: ByteBuffer? = null

    /**
     * The JNI bridge reads frames with get_direct_buffer_address(), so a heap
     * buffer from ByteBuffer.wrap() is rejected and no frame would ever reach
     * Rust. Copy into a reused direct buffer instead.
     */
    private fun toDirect(cached: ByteBuffer?, src: ByteArray): ByteBuffer {
        // Capacity must match exactly: the JNI side reads the frame length from
        // get_direct_buffer_capacity(), not from limit().
        var d = cached
        if (d == null || d.capacity() != src.size) {
            d = ByteBuffer.allocateDirect(src.size)
        }
        d.clear()
        d.put(src)
        d.position(0)
        d.limit(src.size)
        return d
    }

    private fun pump() {
        val s = socket ?: return
        try {
            val input = DataInputStream(s.getInputStream())
            while (running.get()) {
                val type = input.readByte()
                val len = input.readInt()
                if (len < 0 || len > (64 shl 20)) {
                    Log.e(TAG, "bad frame length $len")
                    break
                }
                when (type) {
                    MSG_VIDEO -> {
                        val buf = ByteArray(len)
                        input.readFully(buf)
                        val vd = toDirect(videoDirect, buf)
                        videoDirect = vd
                        FFI.onVideoFrameUpdate(vd)
                    }
                    MSG_AUDIO -> {
                        val buf = ByteArray(len)
                        input.readFully(buf)
                        val ad = toDirect(audioDirect, buf)
                        audioDirect = ad
                        FFI.onAudioFrameUpdate(ad)
                    }
                    MSG_ERROR -> {
                        val buf = ByteArray(len)
                        input.readFully(buf)
                        Log.e(TAG, "daemon error: ${String(buf, Charsets.UTF_8)}")
                    }
                    MSG_STOP -> {
                        Log.i(TAG, "daemon stopped")
                        running.set(false)
                    }
                    else -> {
                        val skip = ByteArray(len)
                        input.readFully(skip)
                        Log.w(TAG, "unknown frame ${type.toInt()}")
                    }
                }
            }
        } catch (eof: EOFException) {
            Log.i(TAG, "daemon closed the stream")
        } catch (e: Exception) {
            if (running.get()) {
                Log.w(TAG, "pump ended: $e")
            }
        } finally {
            isActive = false
        }
    }

    private fun randomToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    /**
     * Extracts the packaged helper dex to a path the daemon can read. The
     * daemon runs as root so it can read the app sandbox, but `su -c` keeps the
     * caller's cwd, so pass an absolute path.
     */
    fun ensureDexExtracted(): String? {
        val ctx = RootAgent.context() ?: return null
        val dir = File(ctx.filesDir, "roothelper")
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "cannot create ${dir.absolutePath}")
            return null
        }
        val dest = File(dir, "classes.dex")
        try {
            ctx.assets.open("roothelper/classes.dex").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest.setReadable(true, false)
            Log.i(TAG, "dex extracted: ${dest.absolutePath} ${dest.length()} bytes")
            return dest.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "dex extraction failed", e)
            return null
        }
    }
}

package com.carriez.flutter_hbb

import android.content.Context
import android.os.SystemClock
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
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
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
    private const val PROTOCOL_VERSION = 2
    private const val CONNECT_TIMEOUT_MS = 4000
    private const val HANDSHAKE_TIMEOUT_MS = 4000

    /** Every video/audio payload starts with the daemon's capture timestamp. */
    private const val TS_BYTES = 8
    private const val LAG_LOG_INTERVAL_MS = 3000L

    /** app_process needs a moment to boot the JVM before the port opens. */
    private const val CONNECT_DEADLINE_MS = 8000L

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

    /**
     * Every socket write goes through this single worker so no network call can
     * ever run on the UI thread (Android throws NetworkOnMainThreadException).
     */
    private val writers = Executors.newSingleThreadExecutor { r ->
        Thread(r, "rd-root-writer").apply { isDaemon = true }
    }

    /**
     * Signalled whenever a start attempt finishes or a session ends, so callers
     * can wait without a latch that an earlier stop() may already have released.
     * (java.lang.Object maps to Any in Kotlin, which has no wait/notify.)
     */
    private val stateLock = ReentrantLock()
    private val stateCond = stateLock.newCondition()

    /** True while a start attempt is in flight. Guarded by [stateLock]. */
    private var starting = false

    /** Guards against piling up prewarm attempts. */
    private val warming = AtomicBoolean(false)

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
    @Synchronized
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

        stateLock.lock()
        try {
            starting = true
        } finally {
            stateLock.unlock()
        }

        val cmd = "CLASSPATH=$dexPath app_process /system/bin " +
                "com.carriez.roothelper.RootHelperDaemon " +
                "--serve $localPort $localToken $width $height $dpi"
        Log.i(TAG, "launching daemon: $cmd")

        try {
            process = ProcessBuilder("su", "-c", cmd)
                .redirectErrorStream(true)
                .start()
            // Marked running before the handshake so connect()'s abort guard
            // only trips when stop() was called.
            running.set(true)
            // Drain the helper's stdout so its pipe never fills up.
            thread(isDaemon = true, name = "rd-root-daemon-out") {
                try {
                    process?.inputStream?.bufferedReader()?.forEachLine { line ->
                        Log.d(TAG, "daemon: $line")
                    }
                } catch (ignored: Exception) {
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            finishStart(false)
            stop()
            return false
        }

        if (!connect()) {
            Log.e(TAG, "connect failed")
            finishStart(false)
            stop()
            return false
        }

        isActive = true
        videoLag.reset()
        audioLag.reset()
        lagWindowStart = 0L
        readerThread = thread(isDaemon = true, name = "rd-root-reader") { pump() }
        finishStart(true)
        Log.i(TAG, "daemon session active on port $localPort")
        return true
    }

    private fun finishStart(ok: Boolean) {
        stateLock.lock()
        try {
            starting = false
            if (!ok) {
                isActive = false
            }
            stateCond.signalAll()
        } finally {
            stateLock.unlock()
        }
    }

    /**
     * Waits (bounded) for a start that is running on another thread.
     *
     * MainService asks for this from a capture callback, where kicking off `su`
     * and a socket connect would freeze the app, so the session is warmed up in
     * the background and the caller only ever waits here.
     *
     * A plain CountDownLatch was wrong here: stop() released the latch of the
     * *previous* session, so a start that had only just begun looked finished
     * and awaitActive() returned false 0.3 s before the daemon actually came up.
     */
    fun awaitActive(timeoutMs: Long): Boolean {
        if (isActive) {
            return true
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        stateLock.lock()
        try {
            while (!isActive) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining <= 0L) {
                    return false
                }
                if (!starting) {
                    // Nothing in flight yet: prewarm() may not have reached
                    // start() so far, so poll in short slices.
                    stateCond.await(minOf(remaining, 100L), TimeUnit.MILLISECONDS)
                } else {
                    stateCond.await(remaining, TimeUnit.MILLISECONDS)
                }
            }
            return true
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return isActive
        } finally {
            stateLock.unlock()
        }
    }

    fun stop() {
        Log.i(TAG, "stopping")
        isActive = false
        running.set(false)
        stateLock.lock()
        try {
            starting = false
            stateCond.signalAll()
        } finally {
            stateLock.unlock()
        }
        val oldSocket = socket
        val oldOut = out
        socket = null
        out = null
        // Handshake and close on the writer worker: calling these from the UI
        // thread would throw NetworkOnMainThreadException.
        try {
            writers.execute {
                try {
                    oldOut?.writeByte(CMD_QUIT.toInt())
                    oldOut?.writeInt(0)
                    oldOut?.flush()
                } catch (ignored: Exception) {
                }
                try {
                    oldSocket?.close()
                } catch (ignored: Exception) {
                }
            }
        } catch (ignored: Exception) {
        }
        try {
            readerThread?.join(600)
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

    /**
     * @param mask  RustDesk's mouse mask `(type & 7) | (button << 3)` or a touch
     *              pan mask; the daemon translates it to an Android action
     * @param x     horizontal position in captured-screen pixels
     * @param y     vertical position in captured-screen pixels
     */
    fun sendPointer(mask: Int, x: Int, y: Int, mouse: Boolean) {
        // Rust hands us coordinates in the captured (possibly half-scaled)
        // space, while the daemon injects into the real display. Apply the same
        // scale InputService uses.
        val scale = if (SCREEN_INFO.scale > 1) SCREEN_INFO.scale else 1
        val payload = ByteBuffer.allocate(12)
        payload.putInt(mask)
        payload.putInt(x * scale)
        payload.putInt(y * scale)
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
        val (w, h, dpi) = captureSize()
        return start(dex, w, h, dpi)
    }

    /**
     * The daemon has to mirror exactly what Rust configured, otherwise the
     * frames handed to FFI.onVideoFrameUpdate do not match the encoder. So use
     * the same SCREEN_INFO the stock pipeline uses, and only fall back to the
     * window manager before Rust has published it.
     */
    private fun captureSize(): Triple<Int, Int, Int> {
        val info = SCREEN_INFO
        if (info.width > 1 && info.height > 1) {
            return Triple(info.width, info.height, info.dpi)
        }
        return screenSize()
    }

    /**
     * Warms the session up on a background thread.
     *
     * Call this as soon as the service is about to start so that by the time
     * MainService asks for capture the daemon is already streaming and nothing
     * has to wait on `su`.
     */
    fun prewarm() {
        if (isActive || !RootAgent.isEnabled()) {
            return
        }
        if (!warming.compareAndSet(false, true)) {
            return
        }
        thread(isDaemon = true, name = "rd-root-prewarm") {
            try {
                Log.i(TAG, "prewarm result: " + startForCurrentDisplay())
            } finally {
                warming.set(false)
            }
        }
    }

    private fun sendCommand(type: Byte, payload: ByteArray) {
        if (!isActive) {
            return
        }
        // Pointer/key callbacks arrive on arbitrary threads; the write is queued
        // so it can never run on the UI thread.
        try {
            writers.execute {
                val o = out ?: return@execute
                try {
                    o.writeByte(type.toInt())
                    o.writeInt(payload.size)
                    o.write(payload)
                    o.flush()
                } catch (e: Exception) {
                    Log.w(TAG, "sendCommand failed: $e")
                    isActive = false
                    running.set(false)
                }
            }
        } catch (ignored: Exception) {
        }
    }

    // ------------------------------------------------------------- plumbing --

    private fun connect(): Boolean {
        val deadline = System.currentTimeMillis() + CONNECT_DEADLINE_MS
        while (System.currentTimeMillis() < deadline) {
            if (!running.get()) {
                Log.w(TAG, "connect aborted, session no longer running")
                return false
            }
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
     * Transport-delay probe. The daemon stamps each frame with
     * SystemClock.elapsedRealtime() when the frame/chunk becomes available; the
     * app subtracts its own reading of the same clock on arrival. `readMs` is
     * the time spent blocked inside readFully, which exposes head-of-line
     * blocking behind a multi-megabyte video frame.
     *
     * Logged every 3 s as "lag video n=.. avg=.. max=.. readAvg=.. | audio ...".
     * The difference between the audio and video averages is how much extra
     * delay the audio path carries in the daemon -> app direction.
     */
    private class LagStat {
        private var frames = 0
        private var totalLag = 0L
        private var maxLag = 0L
        private var totalRead = 0L

        fun add(lagMs: Long, readMs: Long) {
            frames++
            totalLag += lagMs
            if (lagMs > maxLag) {
                maxLag = lagMs
            }
            totalRead += readMs
        }

        fun summary(): String {
            val n = if (frames > 0) frames else 1
            return "n=$frames avg=${totalLag / n}ms max=${maxLag}ms readAvg=${totalRead / n}ms"
        }

        fun reset() {
            frames = 0
            totalLag = 0L
            maxLag = 0L
            totalRead = 0L
        }
    }

    private val videoLag = LagStat()
    private val audioLag = LagStat()
    private var lagWindowStart = 0L

    private fun maybeLogLag(now: Long) {
        if (lagWindowStart == 0L) {
            lagWindowStart = now
            return
        }
        if (now - lagWindowStart < LAG_LOG_INTERVAL_MS) {
            return
        }
        lagWindowStart = now
        Log.i(TAG, "lag video ${videoLag.summary()} | audio ${audioLag.summary()}")
        videoLag.reset()
        audioLag.reset()
    }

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
                        val readStart = SystemClock.elapsedRealtime()
                        val captureAt = input.readLong()
                        val body = len - TS_BYTES
                        if (body <= 0) {
                            Log.e(TAG, "bad video payload $body")
                            break
                        }
                        val buf = ByteArray(body)
                        input.readFully(buf)
                        val readEnd = SystemClock.elapsedRealtime()
                        videoLag.add(readEnd - captureAt, readEnd - readStart)
                        val vd = toDirect(videoDirect, buf)
                        videoDirect = vd
                        FFI.onVideoFrameUpdate(vd)
                        maybeLogLag(readEnd)
                    }
                    MSG_AUDIO -> {
                        val readStart = SystemClock.elapsedRealtime()
                        val captureAt = input.readLong()
                        val body = len - TS_BYTES
                        if (body <= 0) {
                            Log.e(TAG, "bad audio payload $body")
                            break
                        }
                        val buf = ByteArray(body)
                        input.readFully(buf)
                        val readEnd = SystemClock.elapsedRealtime()
                        audioLag.add(readEnd - captureAt, readEnd - readStart)
                        val ad = toDirect(audioDirect, buf)
                        audioDirect = ad
                        FFI.onAudioFrameUpdate(ad)
                        maybeLogLag(readEnd)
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
        val marker = File(dir, "stamp")
        val stamp = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime.toString()
        } catch (e: Exception) {
            ""
        }
        // Unpacking on every service start costs a copy plus a fsync; the stamp
        // keeps it to once per installed build.
        if (dest.exists() && dest.length() > 0L && stamp.isNotEmpty() &&
            marker.exists() && marker.readText().trim() == stamp
        ) {
            return dest.absolutePath
        }
        return try {
            ctx.assets.open("roothelper/classes.dex").use { input ->
                dest.outputStream().use { output -> input.copyTo(output) }
            }
            dest.setReadable(true, false)
            if (stamp.isNotEmpty()) {
                marker.writeText(stamp)
            }
            Log.i(TAG, "dex extracted: ${dest.absolutePath} ${dest.length()} bytes")
            dest.absolutePath
        } catch (e: Exception) {
            Log.e(TAG, "dex extraction failed", e)
            null
        }
    }
}

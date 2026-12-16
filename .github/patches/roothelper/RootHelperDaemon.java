package com.carriez.roothelper;

import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * RDGEN root helper daemon.
 *
 * Runs as uid 0 (launched with `su -c app_process ...`) and streams the raw
 * material RustDesk needs, without touching MediaProjection or accessibility:
 *
 *   video - VirtualDisplay fed by an ImageReader (RGBA_8888), the same frame
 *           shape the app already hands to FFI.onVideoFrameUpdate
 *   audio - AudioRecord(REMOTE_SUBMIX) as f32 stereo 48 kHz, matching
 *           FFI.onAudioFrameUpdate
 *   input - reverse direction: the app sends touch/mouse/key events and the
 *           daemon injects them through InputManagerGlobal
 *
 * The Rust pipeline is untouched: this only replaces where Kotlin gets frames.
 *
 * Transport: loopback TCP with a shared token, because a filesystem socket
 * would need matching uid/permissions and an abstract socket depends on
 * SELinux. Protocol is length-prefixed and defined below.
 */
public final class RootHelperDaemon {
    private static final String TAG = "RD_ROOT_DAEMON";

    /** Daemon -> app frame types. */
    static final byte MSG_VIDEO = 'V';
    static final byte MSG_AUDIO = 'A';
    static final byte MSG_READY = 'R';
    static final byte MSG_ERROR = 'E';
    static final byte MSG_STOP = 'S';

    /** App -> daemon command types. */
    static final byte CMD_HELLO = 'H';
    static final byte CMD_TOUCH = 'T';
    static final byte CMD_MOUSE = 'M';
    static final byte CMD_KEY = 'K';
    static final byte CMD_QUIT = 'Q';

    private static final int PROTOCOL_VERSION = 1;
    private static final int AUDIO_RATE = 48000;
    private static final int AUDIO_CHANNELS = 2;
    /** RustDesk's Android audio encoder consumes exact 960-sample batches. */
    private static final int AUDIO_BATCH_SAMPLES = 960;
    private static final int AUDIO_BATCH_BYTES = AUDIO_BATCH_SAMPLES * 4;

    private final AtomicBoolean running = new AtomicBoolean(true);
    private final int width;
    private final int height;
    private final int dpi;
    private final String token;

    private ImageReader imageReader;
    private Object virtualDisplay;
    private AudioRecord audioRecord;
    private volatile DataOutputStream out;
    private volatile boolean subscribed = false;
    private volatile Thread videoThread;
    private volatile Thread audioThread;

    /**
     * Frame-available signal. acquireLatestImage() returns null straight away
     * when the screen has not changed, so pumping in a tight loop pegged one
     * core at 100% for the whole session. The ImageReader listener sets this
     * flag and wakes the pump instead, so an idle screen costs nothing.
     */
    private final Object videoSignal = new Object();
    private volatile boolean videoFrameAvailable = false;
    private HandlerThread imageThread;

    private RootHelperDaemon(int width, int height, int dpi, String token) {
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.token = token;
    }

    public static void main(String[] args) {
        // --serve <port> <token> <width> <height> <dpi>
        // --probe                       (diagnostic, logs RD_ROOT_POC)
        try {
            if (args.length > 0 && "--probe".equals(args[0])) {
                RootHelperProbe.run();
                return;
            }
            if (args.length < 6 || !"--serve".equals(args[0])) {
                Log.e(TAG, "usage: --serve <port> <token> <w> <h> <dpi> | --probe");
                return;
            }
            int port = Integer.parseInt(args[1]);
            String token = args[2];
            int w = Integer.parseInt(args[3]);
            int h = Integer.parseInt(args[4]);
            int dpi = Integer.parseInt(args[5]);
            new RootHelperDaemon(w, h, dpi, token).serve(port);
        } catch (Throwable t) {
            Log.e(TAG, "fatal", t);
        }
    }

    // --------------------------------------------------------------- server --

    private void serve(int port) throws IOException {
        Log.i(TAG, "starting: uid=" + uid() + " size=" + width + "x" + height
                + " port=" + port);
        if (uid() != 0) {
            Log.e(TAG, "not root, refusing to start");
            return;
        }
        prepareSystemContext();

        ServerSocket server = new ServerSocket(port, 1,
                InetAddress.getByName("127.0.0.1"));
        // A failed launch (bad token, aborted connect, app killed before the
        // handshake) would otherwise leave this process blocked in accept()
        // forever, since nothing would ever connect and close the socket.
        server.setSoTimeout(15000);
        Log.i(TAG, "listening on 127.0.0.1:" + port);
        try {
            Socket client;
            try {
                client = server.accept();
            } catch (IOException io) {
                if (!running.get()) {
                    return;
                }
                Log.w(TAG, "accept failed: " + io);
                return;
            }
            Log.i(TAG, "client connected");
            try {
                handleClient(client);
            } catch (Throwable t) {
                Log.w(TAG, "client session ended: " + t);
            } finally {
                teardownSession();
                closeQuietly(client);
                // One daemon serves exactly one session. Staying up after the
                // client disconnected leaked ~50 MB PSS per session: RootBridge
                // always launches a fresh daemon (new port/token) on the next
                // start, so nothing ever reconnected to this one.
                Log.i(TAG, "client disconnected, exiting");
            }
        } finally {
            closeQuietly(server);
            teardownSession();
            Log.i(TAG, "server loop exited");
        }
    }

    private void handleClient(Socket client) throws Exception {
        client.setTcpNoDelay(true);
        DataInputStream in = new DataInputStream(client.getInputStream());
        DataOutputStream output = new DataOutputStream(client.getOutputStream());

        // Handshake: version, token length, token.
        int version = in.readInt();
        int tokenLen = in.readInt();
        if (tokenLen < 0 || tokenLen > 512) {
            Log.e(TAG, "bad token length " + tokenLen);
            return;
        }
        byte[] tokenBytes = new byte[tokenLen];
        in.readFully(tokenBytes);
        String gotToken = new String(tokenBytes, "UTF-8");
        if (version != PROTOCOL_VERSION || !token.equals(gotToken)) {
            Log.e(TAG, "handshake rejected (version=" + version + ")");
            writeError(output, "handshake rejected");
            return;
        }
        Log.i(TAG, "handshake ok");

        out = output;
        writeReady(output);

        subscribed = true;
        if (!startVideo(output)) {
            Log.e(TAG, "video source unavailable, dropping session");
            return;
        }
        startAudio(output);
        Log.i(TAG, "session streaming");
        readCommands(in);
    }

    /**
     * Stops producers before tearing down their surfaces: releasing the
     * VirtualDisplay while the ImageReader is still being written to (or the
     * other way round) is what crashed the first build.
     */
    private void teardownSession() {
        subscribed = false;
        out = null;
        synchronized (videoSignal) {
            videoFrameAvailable = true;
            videoSignal.notifyAll();
        }
        joinQuietly(audioThread);
        joinQuietly(videoThread);
        audioThread = null;
        videoThread = null;

        if (virtualDisplay != null) {
            try {
                Method rel = virtualDisplay.getClass().getMethod("release");
                rel.setAccessible(true);
                rel.invoke(virtualDisplay);
                Log.d(TAG, "virtual display released");
            } catch (Throwable t) {
                Log.w(TAG, "virtual display release failed: " + t);
            }
            virtualDisplay = null;
        }
        if (imageReader != null) {
            try {
                imageReader.setOnImageAvailableListener(null, null);
            } catch (Throwable ignored) {
            }
            try {
                imageReader.close();
                Log.d(TAG, "image reader closed");
            } catch (Throwable t) {
                Log.w(TAG, "image reader close failed: " + t);
            }
            imageReader = null;
        }
        if (imageThread != null) {
            try {
                imageThread.quitSafely();
            } catch (Throwable ignored) {
            }
            imageThread = null;
        }
        if (audioRecord != null) {
            try {
                audioRecord.stop();
            } catch (Throwable ignored) {
            }
            try {
                audioRecord.release();
            } catch (Throwable ignored) {
            }
            audioRecord = null;
        }
    }

    private void readCommands(DataInputStream in) {
        try {
            while (running.get() && subscribed) {
                byte type = in.readByte();
                int len = in.readInt();
                if (len < 0 || len > 1 << 20) {
                    Log.e(TAG, "bad command length " + len);
                    return;
                }
                byte[] payload = new byte[len];
                in.readFully(payload);
                switch (type) {
                    case CMD_TOUCH:
                        injectPointer(payload, false);
                        break;
                    case CMD_MOUSE:
                        injectPointer(payload, true);
                        break;
                    case CMD_KEY:
                        injectKey(payload);
                        break;
                    case CMD_QUIT:
                        Log.i(TAG, "quit requested");
                        return;
                    default:
                        Log.w(TAG, "unknown command " + (char) type);
                }
            }
        } catch (EOFException eof) {
            Log.i(TAG, "client closed");
        } catch (Throwable t) {
            Log.w(TAG, "command loop error: " + t);
        }
    }

    // ---------------------------------------------------------------- video --

    /** Creates the capture source synchronously so failures surface early. */
    private boolean startVideo(DataOutputStream output) {
        try {
            createVideoSource();
        } catch (Throwable e) {
            Log.e(TAG, "video source failed", e);
            writeError(output, "video: " + e);
            return false;
        }
        Thread t = new Thread(new Runnable() {
            public void run() {
                try {
                    pumpVideo(output);
                } catch (Throwable e) {
                    Log.e(TAG, "video pump failed", e);
                }
            }
        }, "rd-video");
        videoThread = t;
        t.start();
        return true;
    }

    private void createVideoSource() throws Exception {
        imageReader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4);
        // Wake the video pump on demand instead of letting it spin on
        // acquireLatestImage(). A dedicated HandlerThread because the daemon
        // never runs Looper.loop() on its main thread.
        imageThread = new HandlerThread("rd-image");
        imageThread.start();
        imageReader.setOnImageAvailableListener(new ImageReader.OnImageAvailableListener() {
            @Override
            public void onImageAvailable(ImageReader reader) {
                synchronized (videoSignal) {
                    videoFrameAvailable = true;
                    videoSignal.notifyAll();
                }
            }
        }, new Handler(imageThread.getLooper()));
        Surface surface = imageReader.getSurface();
        Object displayManager = systemService("display");
        if (displayManager == null) {
            throw new IllegalStateException("DisplayManager unavailable");
        }
        Method create = displayManager.getClass().getMethod("createVirtualDisplay",
                String.class, int.class, int.class, int.class, Surface.class, int.class);
        create.setAccessible(true);
        int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
        virtualDisplay = create.invoke(displayManager, "rdgen-root", width, height,
                dpi, surface, flags);
        Log.i(TAG, "virtualDisplay=" + (virtualDisplay != null));
        if (virtualDisplay == null) {
            throw new IllegalStateException("createVirtualDisplay returned null");
        }
    }

    private void pumpVideo(DataOutputStream output) {
        byte[] packed = new byte[width * height * 4];
        long lastLog = 0;
        int sent = 0;
        ImageReader reader;
        while (subscribed && running.get()) {
            Image image = null;
            try {
                reader = imageReader;
                if (reader == null) {
                    break;
                }
                // Clear the flag before acquiring so a frame that arrives
                // between these two steps cannot be missed.
                synchronized (videoSignal) {
                    videoFrameAvailable = false;
                }
                image = reader.acquireLatestImage();
                if (image == null) {
                    synchronized (videoSignal) {
                        if (!videoFrameAvailable) {
                            try {
                                videoSignal.wait(50);
                            } catch (InterruptedException ignored) {
                                break;
                            }
                        }
                    }
                    continue;
                }
                Image.Plane plane = image.getPlanes()[0];
                ByteBuffer src = plane.getBuffer();
                int rowStride = plane.getRowStride();
                src.rewind();
                int rowBytes = width * 4;
                if (sent == 0) {
                    Log.i(TAG, "video stride=" + rowStride + " rowBytes=" + rowBytes);
                }
                // ImageReader row stride can exceed width*4; repack so the app
                // receives tightly packed RGBA, which is what
                // FFI.onVideoFrameUpdate expects.
                if (rowStride == rowBytes) {
                    src.get(packed, 0, Math.min(packed.length, src.remaining()));
                } else {
                    for (int y = 0; y < height; y++) {
                        int srcPos = y * rowStride;
                        if (srcPos + rowBytes > src.limit()) {
                            break;
                        }
                        src.position(srcPos);
                        src.get(packed, y * rowBytes, rowBytes);
                    }
                }
                synchronized (output) {
                    output.writeByte(MSG_VIDEO);
                    output.writeInt(packed.length);
                    output.write(packed);
                    output.flush();
                }
                sent++;
                long now = SystemClock.elapsedRealtime();
                if (now - lastLog > 5000) {
                    Log.i(TAG, "video frames sent=" + sent);
                    lastLog = now;
                }
            } catch (IOException io) {
                Log.w(TAG, "video write failed: " + io);
                return;
            } catch (Throwable t) {
                Log.w(TAG, "video frame error: " + t);
            } finally {
                if (image != null) {
                    try {
                        image.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
    }

    // ---------------------------------------------------------------- audio --

    private void startAudio(DataOutputStream output) {
        Thread t = new Thread(new Runnable() {
            public void run() {
                AudioRecord rec = null;
                try {
                    int minBuf = AudioRecord.getMinBufferSize(AUDIO_RATE,
                            AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_FLOAT);
                    if (minBuf <= 0) {
                        throw new IllegalStateException("getMinBufferSize=" + minBuf);
                    }
                    // Latency tuning: read in 20 ms slices (2 x 960 samples) and
                    // keep the AudioRecord buffer large enough to absorb
                    // scheduling jitter. The read size is what bounds latency;
                    // the buffer only buys tolerance, so it stays at 4 slices
                    // (~80 ms) like before - a 2-slice buffer overran whenever
                    // the writer thread waited for the video thread's
                    // synchronized(output) slot, and the lost samples were
                    // audible as gaps. Rust's encoder still gets whole
                    // 960-sample batches; it just gets them twice as often.
                    int readBytes = AUDIO_BATCH_BYTES * 2;
                    int recordBufferBytes = Math.max(minBuf, readBytes * 4);
                    rec = new AudioRecord.Builder()
                            .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                            .setAudioFormat(new AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                                    .setSampleRate(AUDIO_RATE)
                                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                                    .build())
                            .setBufferSizeInBytes(recordBufferBytes)
                            .build();
                    if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                        throw new IllegalStateException("state=" + rec.getState());
                    }
                    audioRecord = rec;
                    rec.startRecording();
                    Log.i(TAG, "audio started, readBytes=" + readBytes
                            + " bufferBytes=" + recordBufferBytes);

                    // ENCODING_PCM_FLOAT must be read through the ByteBuffer
                    // overload: the byte[] one returns ERROR_INVALID_OPERATION
                    // on several devices, which is why the first build streamed
                    // no audio at all.
                    ByteBuffer direct = ByteBuffer.allocateDirect(readBytes);
                    byte[] raw = new byte[readBytes];
                    long lastLog = 0;
                    int chunks = 0;
                    int readErrors = 0;
                    while (subscribed && running.get()) {
                        direct.clear();
                        int n = rec.read(direct, readBytes, AudioRecord.READ_BLOCKING);
                        if (n <= 0) {
                            if (n < 0 && readErrors++ < 3) {
                                Log.e(TAG, "audio read error " + n);
                            }
                            continue;
                        }
                        int bytes = Math.min(n, readBytes);
                        bytes = bytes / AUDIO_BATCH_BYTES * AUDIO_BATCH_BYTES;
                        if (bytes <= 0) {
                            continue;
                        }
                        direct.position(0);
                        direct.get(raw, 0, bytes);
                        synchronized (output) {
                            output.writeByte(MSG_AUDIO);
                            output.writeInt(bytes);
                            output.write(raw, 0, bytes);
                            output.flush();
                        }
                        chunks++;
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastLog > 5000) {
                            Log.i(TAG, "audio chunks sent=" + chunks);
                            lastLog = now;
                        }
                    }
                } catch (Throwable e) {
                    Log.e(TAG, "audio failed", e);
                    writeError(output, "audio: " + e);
                } finally {
                    if (rec != null) {
                        try {
                            rec.stop();
                        } catch (Throwable ignored) {
                        }
                        try {
                            rec.release();
                        } catch (Throwable ignored) {
                        }
                    }
                }
            }
        }, "rd-audio");
        audioThread = t;
        t.start();
    }

    // ---------------------------------------------------------------- input --

    // RustDesk's mouse mask is `(type & 7) | (button << 3)`, not an Android
    // action. Using it verbatim meant LEFT_DOWN=9 was injected as
    // AMOTION_EVENT_ACTION_HOVER_ENTER and LEFT_UP=10 as an invalid action, so
    // the pointer stayed down forever and InputDispatcher rejected everything
    // after it ("inject failed action=0" once the pointer is already down).
    private static final int MOUSE_TYPE_MASK = 7;
    private static final int MOUSE_TYPE_MOVE = 0;
    private static final int MOUSE_TYPE_DOWN = 1;
    private static final int MOUSE_TYPE_UP = 2;
    private static final int MOUSE_TYPE_WHEEL = 3;
    private static final int BUTTON_LEFT = 1;
    private static final int BUTTON_RIGHT = 2;
    private static final int BUTTON_WHEEL = 4;
    private static final int BUTTON_BACK = 8;

    /** Touch pan masks sent for PointerDeviceEvent.TouchEvent. */
    private static final int TOUCH_PAN_START = 4;
    private static final int TOUCH_PAN_UPDATE = 5;
    private static final int TOUCH_PAN_END = 6;

    private static final int LONG_PRESS_MS = 700;
    private static final int RECENTS_DELAY_MS = 200;

    /**
     * A mouse DOWN is held back this long before ACTION_DOWN goes to the host.
     *
     * A touch controller sends one tap as two presses: a DOWN at finger-down
     * (input_model.dart's onLongPressDown hook, used for mobile peers) and a
     * second DOWN+CANCEL+DOWN+UP only once the Tap recognizer wins - which is
     * delayed by Flutter's double-tap timeout, so the second press arrives
     * 350-450ms after the first. Injecting the first press immediately makes
     * soft keyboards (Trime's long-press threshold is ~300ms) commit the
     * long-press symbol for the held press and then the letter for the second
     * one: tapping q/w/e typed "!q@w#e". InputService never sees this because
     * dispatchGesture() only runs on UP and measures the duration from the
     * last startGesture(), which the second DOWN resets.
     *
     * Holding the DOWN keeps that abandoned first press off the host, while
     * drags still get a live DOWN as soon as the pointer moves.
     */
    private static final long PENDING_PRESS_MS = 250;
    /** Press duration of a tap that was released before the DOWN was flushed. */
    private static final long TAP_HOLD_MS = 16;

    private long downTime;
    private boolean pointerDown;
    /**
     * Last absolute pointer position, in real display pixels. The client only
     * carries a position on mouse MOVE events; every other mouse event arrives
     * with x = y = 0 (input_model.dart processEventToPeer zeroes them on
     * down/up/buttons), so the host has to remember it - this mirrors
     * InputService's mouseX/mouseY.
     */
    private int pointerX;
    private int pointerY;
    private boolean pendingDown;
    private int pendingX;
    private int pendingY;
    private long pendingSeq;
    private boolean recentsScheduled;
    private boolean recentsFired;

    /**
     * payload: [int mask][int x][int y], x/y already in display pixels.
     * `mouse` selects between the mouse mask encoding and the touch pan masks.
     */
    private void injectPointer(byte[] payload, boolean mouse) {
        try {
            ByteBuffer b = ByteBuffer.wrap(payload);
            int mask = b.getInt();
            int x = b.getInt();
            int y = b.getInt();
            if (mouse) {
                handleMouse(mask, x, y);
            } else {
                handleTouch(mask, x, y);
            }
        } catch (Throwable t) {
            Log.w(TAG, "injectPointer error: " + t);
        }
    }

    private void handleTouch(int mask, int x, int y) {
        switch (mask) {
            case TOUCH_PAN_START:
                cancelPendingDown();
                pointerCancel();
                pointerX = Math.max(0, x);
                pointerY = Math.max(0, y);
                pointerDownAt(pointerX, pointerY);
                break;
            case TOUCH_PAN_UPDATE:
                // A pan update carries the movement delta, not a position:
                // input_model.dart sends the trackpad delta for Android peers,
                // and InputService subtracts it for the same reason.
                pointerX = Math.max(0, pointerX - x);
                pointerY = Math.max(0, pointerY - y);
                if (pointerDown) {
                    pointerMoveTo(pointerX, pointerY);
                } else {
                    pointerDownAt(pointerX, pointerY);
                }
                break;
            case TOUCH_PAN_END:
                if (pointerDown) {
                    pointerUpAt(pointerX, pointerY);
                }
                pointerX = Math.max(0, x);
                pointerY = Math.max(0, y);
                break;
            default:
                // A bare tap arrives as a mouse event, not as a touch event.
                break;
        }
    }

    private void handleMouse(int mask, int x, int y) {
        int type = mask & MOUSE_TYPE_MASK;
        int buttons = mask >> 3;
        switch (type) {
            case MOUSE_TYPE_MOVE:
                // The only mouse event that carries a real position.
                pointerX = x;
                pointerY = y;
                if (pendingDown) {
                    // Movement means it is a drag, not an abandoned tap press.
                    if (pointerX != pendingX || pointerY != pendingY) {
                        flushPendingDown();
                    }
                }
                if (pointerDown) {
                    pointerMoveTo(pointerX, pointerY);
                }
                break;
            case MOUSE_TYPE_DOWN:
                if ((buttons & BUTTON_WHEEL) != 0) {
                    scheduleRecents();
                } else if ((buttons & BUTTON_LEFT) != 0) {
                    onLeftDown();
                }
                break;
            case MOUSE_TYPE_UP:
                if ((buttons & BUTTON_WHEEL) != 0) {
                    handleWheelButtonUp();
                } else if ((buttons & BUTTON_BACK) != 0) {
                    tapKey(KeyEvent.KEYCODE_BACK);
                } else if ((buttons & BUTTON_RIGHT) != 0) {
                    injectLongPress(pointerX, pointerY);
                } else if ((buttons & BUTTON_LEFT) != 0) {
                    onLeftUp();
                }
                break;
            case MOUSE_TYPE_WHEEL:
                // For a wheel tick Rust sends the delta in y, not a position.
                scrollBy(y);
                break;
            default:
                break;
        }
    }

    /**
     * LEFT DOWN: start a pending press instead of injecting ACTION_DOWN right
     * away, see [PENDING_PRESS_MS]. The press is flushed when the pointer
     * moves (drag), when the hold timer expires (real long press), or turned
     * into a complete tap when the matching UP arrives first.
     */
    private synchronized void onLeftDown() {
        if (pendingDown) {
            // Duplicate press of one tap (the controller sends another DOWN
            // when its Tap recognizer resolves); the UP that follows ends the
            // pending press, so ignore this one.
            return;
        }
        if (pointerDown) {
            // A new press while one was left down restarts it.
            pointerCancel();
            pointerDownAt(pointerX, pointerY);
            return;
        }
        pendingDown = true;
        pendingX = pointerX;
        pendingY = pointerY;
        final long seq = ++pendingSeq;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(PENDING_PRESS_MS);
                } catch (InterruptedException ignored) {
                    return;
                }
                synchronized (RootHelperDaemon.this) {
                    if (pendingDown && pendingSeq == seq) {
                        pendingDown = false;
                        pointerDownAt(pendingX, pendingY);
                    }
                }
            }
        }, "rd-press");
        t.setDaemon(true);
        t.start();
    }

    private synchronized void flushPendingDown() {
        if (!pendingDown) {
            return;
        }
        pendingDown = false;
        pendingSeq++;
        pointerDownAt(pendingX, pendingY);
    }

    private synchronized void cancelPendingDown() {
        pendingDown = false;
        pendingSeq++;
    }

    private synchronized void onLeftUp() {
        if (pendingDown) {
            // The press never reached the host; replay the whole gesture as a
            // short tap now, the same shape InputService's gesture produces.
            pendingDown = false;
            pendingSeq++;
            int x = pendingX;
            int y = pendingY;
            pointerDownAt(x, y);
            sleepQuietly(TAP_HOLD_MS);
            pointerUpAt(x, y);
            return;
        }
        if (pointerDown) {
            pointerUpAt(pointerX, pointerY);
        }
    }

    private synchronized void pointerDownAt(int x, int y) {
        long now = SystemClock.uptimeMillis();
        downTime = now;
        pointerDown = true;
        sendMotion(downTime, now, MotionEvent.ACTION_DOWN, x, y);
    }

    private synchronized void pointerMoveTo(int x, int y) {
        sendMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y);
    }

    private synchronized void pointerUpAt(int x, int y) {
        pointerDown = false;
        sendMotion(downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y);
    }

    /** Drops a pointer that was left down (new gesture, or a lost UP). */
    private synchronized void pointerCancel() {
        if (!pointerDown) {
            return;
        }
        long now = SystemClock.uptimeMillis();
        pointerDown = false;
        sendMotion(downTime, now, MotionEvent.ACTION_CANCEL, pointerX, pointerY);
    }

    private boolean sendMotion(long down, long eventTime, int action, float x, float y) {
        MotionEvent ev = MotionEvent.obtain(down, eventTime, action, x, y, 0);
        // Without a real source InputDispatcher sees SOURCE_CLASS_POINTER only
        // and cannot match the event to a window's input config.
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        boolean ok = inject(ev);
        ev.recycle();
        if (!ok) {
            Log.w(TAG, "inject failed action=" + action + " x=" + x + " y=" + y);
        }
        return ok;
    }

    /**
     * Replays a long press: Android has no injectable "long press" flag, the
     * hold has to be real time between DOWN and UP.
     */
    private void injectLongPress(int x, int y) {
        cancelPendingDown();
        pointerCancel();
        pointerDownAt(x, y);
        PointerHold hold = new PointerHold(x, y, LONG_PRESS_MS);
        Thread t = new Thread(hold, "rd-longpress");
        t.setDaemon(true);
        t.start();
    }

    private final class PointerHold implements Runnable {
        private final int x;
        private final int y;
        private final long holdMs;

        PointerHold(int x, int y, long holdMs) {
            this.x = x;
            this.y = y;
            this.holdMs = holdMs;
        }

        @Override
        public void run() {
            try {
                Thread.sleep(holdMs);
            } catch (InterruptedException ignored) {
                return;
            }
            synchronized (RootHelperDaemon.this) {
                if (pointerDown) {
                    pointerUpAt(x, y);
                }
            }
        }
    }

    /** Wheel-button hold = recents, quick tap = home (matches InputService). */
    private void scheduleRecents() {
        if (recentsScheduled) {
            return;
        }
        recentsScheduled = true;
        recentsFired = false;
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    Thread.sleep(RECENTS_DELAY_MS);
                } catch (InterruptedException ignored) {
                    return;
                }
                if (recentsScheduled) {
                    recentsFired = true;
                    tapKey(KeyEvent.KEYCODE_APP_SWITCH);
                }
            }
        }, "rd-recents");
        t.setDaemon(true);
        t.start();
    }

    private void handleWheelButtonUp() {
        boolean fired = recentsFired;
        recentsScheduled = false;
        recentsFired = false;
        if (!fired) {
            tapKey(KeyEvent.KEYCODE_HOME);
        }
    }

    /**
     * Scroll as a short drag; Android exposes no injectable wheel axis.
     *
     * The drag has to take real time. Issuing DOWN, MOVE and UP in the same
     * millisecond leaves a zero-length velocity trail and the gesture is
     * ignored (verified on the Android 15 emulator: a list does not move at
     * all), so one wheel tick is spread over ~50ms like InputService's
     * WHEEL_DURATION stroke.
     */
    private void scrollBy(int delta) {
        if (delta == 0 || pointerDown || pendingDown) {
            return;
        }
        int step = delta < 0 ? -MOUSE_WHEEL_STEP : MOUSE_WHEEL_STEP;
        int from = pointerY;
        int to = Math.max(0, from + step);
        if (to == from) {
            return;
        }
        pointerDownAt(pointerX, from);
        sleepQuietly(WHEEL_DELAY_MS);
        pointerMoveTo(pointerX, (from + to) / 2);
        sleepQuietly(WHEEL_DELAY_MS);
        pointerUpAt(pointerX, to);
        sleepQuietly(WHEEL_DELAY_MS);
    }

    private void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static final int MOUSE_WHEEL_STEP = 90;
    private static final long WHEEL_DELAY_MS = 16;

    /** payload: [int action][int keyCode][int metaState] */
    private void injectKey(byte[] payload) {
        try {
            ByteBuffer b = ByteBuffer.wrap(payload);
            int action = b.getInt();
            int keyCode = b.getInt();
            int meta = b.getInt();
            if (keyCode == 0) {
                // KeyEventConverter yields 0 for anything it cannot map.
                return;
            }
            long now = SystemClock.uptimeMillis();
            sendKeyEvent(now, now, action, keyCode, meta);
        } catch (Throwable t) {
            Log.w(TAG, "injectKey error: " + t);
        }
    }

    private void tapKey(int keyCode) {
        long now = SystemClock.uptimeMillis();
        sendKeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0);
        sendKeyEvent(now, now + 20, KeyEvent.ACTION_UP, keyCode, 0);
    }

    private boolean sendKeyEvent(long down, long eventTime, int action, int keyCode, int meta) {
        KeyEvent ev = new KeyEvent(down, eventTime, action, keyCode, 0, meta);
        // The 6-arg constructor already sets SOURCE_KEYBOARD; keep it explicit
        // so a future Android change cannot leave it at SOURCE_UNKNOWN.
        ev.setSource(InputDevice.SOURCE_KEYBOARD);
        boolean ok = inject(ev);
        if (!ok) {
            Log.w(TAG, "inject key failed code=" + keyCode + " action=" + action);
        }
        return ok;
    }

    private boolean inject(InputEvent ev) {
        Object im = inputManager();
        if (im == null) {
            return false;
        }
        try {
            Method m = im.getClass().getMethod("injectInputEvent", InputEvent.class, int.class);
            m.setAccessible(true);
            Object r = m.invoke(im, ev, 0);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            Log.w(TAG, "inject error: " + t);
            return false;
        }
    }

    private volatile Object cachedInputManager;

    private Object inputManager() {
        if (cachedInputManager != null) {
            return cachedInputManager;
        }
        String[] candidates = {
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager",
        };
        for (String cn : candidates) {
            try {
                Class<?> c = Class.forName(cn);
                Method getInstance = c.getMethod("getInstance");
                getInstance.setAccessible(true);
                Object im = getInstance.invoke(null);
                if (im != null) {
                    Log.i(TAG, "input via " + cn);
                    cachedInputManager = im;
                    return im;
                }
            } catch (Throwable t) {
                Log.w(TAG, "input " + cn + " unavailable: " + t);
            }
        }
        return null;
    }

    // --------------------------------------------------------------- system --

    /** Build the system context; required by DisplayManager.createVirtualDisplay. */
    private void prepareSystemContext() {
        try {
            Looper.prepareMainLooper();
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = null;
            try {
                Method current = at.getMethod("currentActivityThread");
                thread = current.invoke(null);
            } catch (Throwable ignored) {
            }
            if (thread == null) {
                Method systemMain = at.getMethod("systemMain");
                systemMain.setAccessible(true);
                thread = systemMain.invoke(null);
                Log.i(TAG, "ActivityThread.systemMain() created");
            }
        } catch (Throwable t) {
            Log.w(TAG, "prepareSystemContext failed: " + t);
        }
    }

    private Object systemService(String name) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method current = at.getMethod("currentActivityThread");
            Object thread = current.invoke(null);
            if (thread == null) {
                Method systemMain = at.getMethod("systemMain");
                systemMain.setAccessible(true);
                thread = systemMain.invoke(null);
            }
            Method getSystemContext = at.getMethod("getSystemContext");
            getSystemContext.setAccessible(true);
            Object ctx = getSystemContext.invoke(thread);
            if (ctx != null) {
                Method getService = ctx.getClass().getMethod("getSystemService", String.class);
                getService.setAccessible(true);
                Object svc = getService.invoke(ctx, name);
                if (svc != null) {
                    return svc;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "systemService(" + name + ") failed: " + t);
        }
        return null;
    }

    // ------------------------------------------------------------- plumbing --

    private static int uid() {
        try {
            Method m = Class.forName("android.os.Process").getMethod("myUid");
            return (Integer) m.invoke(null);
        } catch (Throwable t) {
            return -1;
        }
    }

    private static void writeReady(DataOutputStream output) {
        try {
            synchronized (output) {
                output.writeByte(MSG_READY);
                output.writeInt(4);
                output.writeInt(PROTOCOL_VERSION);
                output.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private static void writeError(DataOutputStream output, String message) {
        try {
            byte[] body = message.getBytes("UTF-8");
            synchronized (output) {
                output.writeByte(MSG_ERROR);
                output.writeInt(body.length);
                output.write(body);
                output.flush();
            }
        } catch (Throwable ignored) {
        }
    }

    private void shutdown() {
        running.set(false);
        teardownSession();
        Log.i(TAG, "stopped");
    }

    private static void joinQuietly(Thread t) {
        if (t == null) {
            return;
        }
        try {
            t.join(2000);
        } catch (Throwable ignored) {
        }
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) {
            return;
        }
        try {
            c.close();
        } catch (Throwable ignored) {
        }
    }
}

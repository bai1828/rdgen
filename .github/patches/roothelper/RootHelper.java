package com.carriez.roothelper;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;

/**
 * RDGEN root-helper proof of concept.
 *
 * Runs as uid 0 (started with `su -c app_process ...`) and checks the three
 * privileged capabilities RustDesk cannot obtain as a normal app:
 *
 *   1. video - VirtualDisplay + MediaCodec (no MediaProjection consent dialog)
 *              requires CAPTURE_VIDEO_OUTPUT
 *   2. audio - AudioRecord(REMOTE_SUBMIX)
 *              requires CAPTURE_AUDIO_OUTPUT
 *   3. input - InputManager.injectInputEvent
 *              requires INJECT_EVENTS
 *
 * Results are logged under the tag RD_ROOT_POC and a PASS/FAIL summary is
 * printed last, so a single `adb logcat -s RD_ROOT_POC` run decides whether
 * the "root helper process" architecture is viable on this device.
 *
 * Probe only: no socket transport, no RustDesk integration.
 */
public final class RootHelper {
    private static final String TAG = "RD_ROOT_POC";

    private static boolean videoOk = false;
    private static boolean audioOk = false;
    private static boolean inputOk = false;

    public static void main(String[] args) {
        Log.i(TAG, "===== RDGEN root helper PoC start =====");
        Log.i(TAG, "uid=" + uid() + " sdk=" + android.os.Build.VERSION.SDK_INT);
        if (uid() != 0) {
            Log.e(TAG, "NOT ROOT (uid=" + uid() + ") - aborting");
            return;
        }

        runSafely("video", new Runnable() {
            public void run() {
                videoOk = testVideo();
            }
        });
        runSafely("audio", new Runnable() {
            public void run() {
                audioOk = testAudio();
            }
        });
        runSafely("input", new Runnable() {
            public void run() {
                inputOk = testInput();
            }
        });

        Log.i(TAG, "===== SUMMARY =====");
        Log.i(TAG, "video=" + (videoOk ? "PASS" : "FAIL"));
        Log.i(TAG, "audio=" + (audioOk ? "PASS" : "FAIL"));
        Log.i(TAG, "input=" + (inputOk ? "PASS" : "FAIL"));
        Log.i(TAG, "all=" + (videoOk && audioOk && inputOk ? "PASS" : "FAIL"));
    }

    private static void runSafely(String name, Runnable body) {
        try {
            body.run();
        } catch (Throwable t) {
            Log.e(TAG, name + " threw", t);
        }
    }

    private static int uid() {
        try {
            Method m = Class.forName("android.os.Process").getMethod("myUid");
            return (Integer) m.invoke(null);
        } catch (Throwable t) {
            return -1;
        }
    }

    // ---------------------------------------------------------------- video --

    private static boolean testVideo() {
        Log.i(TAG, "[video] start");
        final int w = 720;
        final int h = 1280;
        MediaCodec codec = null;
        Object vd = null;
        try {
            MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, 4000000);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 30);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

            codec = MediaCodec.createEncoderByType("video/avc");
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface input = codec.createInputSurface();
            codec.start();
            Log.i(TAG, "[video] encoder started");

            // DisplayManager.createVirtualDisplay(...) is @hide, so it is absent
            // from android.jar; it also requires CAPTURE_VIDEO_OUTPUT. Call it
            // through reflection so this file compiles against the public SDK.
            Object dm = systemService("display");
            if (dm == null) {
                Log.e(TAG, "[video] DisplayManager unavailable");
                return false;
            }
            Method create = dm.getClass().getMethod("createVirtualDisplay",
                    String.class, int.class, int.class, int.class,
                    Surface.class, int.class);
            create.setAccessible(true);
            int flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
                    | DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC;
            vd = create.invoke(dm, "rdgen_poc", w, h, 320, input, flags);
            Log.i(TAG, "[video] virtualDisplay=" + (vd != null));
            if (vd == null) {
                return false;
            }

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int frames = 0;
            long totalBytes = 0;
            long deadline = SystemClock.elapsedRealtime() + 2000;
            while (SystemClock.elapsedRealtime() < deadline) {
                int idx = codec.dequeueOutputBuffer(info, 200000);
                if (idx >= 0) {
                    ByteBuffer buf = codec.getOutputBuffer(idx);
                    if (buf != null && info.size > 0) {
                        frames++;
                        totalBytes += info.size;
                    }
                    codec.releaseOutputBuffer(idx, false);
                } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    Log.i(TAG, "[video] format=" + codec.getOutputFormat());
                }
            }
            Log.i(TAG, "[video] frames=" + frames + " bytes=" + totalBytes);
            return frames > 10;
        } catch (Throwable t) {
            Log.e(TAG, "[video] failed", t);
            return false;
        } finally {
            if (vd != null) {
                try {
                    Method rel = vd.getClass().getMethod("release");
                    rel.setAccessible(true);
                    rel.invoke(vd);
                } catch (Throwable ignored) {
                }
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (Throwable ignored) {
                }
                try {
                    codec.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * Resolve the system Context. `ActivityThread.currentActivityThread()` is
     * null in a bare app_process, so create the system thread first; fall back
     * to the SystemServiceRegistry fetcher table if that is unavailable.
     */
    private static Object systemService(String name) {
        try {
            // ActivityThread.systemMain() requires a prepared main Looper in a
            // bare app_process, otherwise it fails before getSystemContext().
            try {
                Class<?> looper = Class.forName("android.os.Looper");
                Method prepareMain = looper.getMethod("prepareMainLooper");
                prepareMain.setAccessible(true);
                prepareMain.invoke(null);
                Log.i(TAG, "[system] main looper prepared");
            } catch (Throwable t) {
                Log.w(TAG, "[system] prepareMainLooper failed: " + t);
            }
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread;
            try {
                Method current = at.getMethod("currentActivityThread");
                thread = current.invoke(null);
            } catch (Throwable ignored) {
                thread = null;
            }
            if (thread == null) {
                Method systemMain = at.getMethod("systemMain");
                systemMain.setAccessible(true);
                thread = systemMain.invoke(null);
                Log.i(TAG, "[system] ActivityThread.systemMain() created");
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
            Log.w(TAG, "[system] ActivityThread path failed: " + t);
            if (t.getCause() != null) {
                Log.w(TAG, "[system]   cause: " + t.getCause());
            }
        }
        try {
            Class<?> ssr = Class.forName("android.app.SystemServiceRegistry");
            java.lang.reflect.Field f = ssr.getDeclaredField("SYSTEM_SERVICE_FETCHERS");
            f.setAccessible(true);
            java.util.Map<?, ?> fetchers = (java.util.Map<?, ?>) f.get(null);
            Object fetcher = fetchers.get(name);
            if (fetcher != null) {
                Method getService = fetcher.getClass().getMethod("getService",
                        Class.forName("android.app.ContextImpl"));
                getService.setAccessible(true);
                Object svc = getService.invoke(fetcher, (Object) null);
                if (svc != null) {
                    return svc;
                }
            }
            Log.e(TAG, "[system] no fetcher for " + name);
        } catch (Throwable t) {
            Log.e(TAG, "[system] SystemServiceRegistry path failed: " + t);
        }
        return null;
    }

    // ---------------------------------------------------------------- audio --

    private static boolean testAudio() {
        Log.i(TAG, "[audio] start");
        AudioRecord rec = null;
        try {
            final int rate = 48000;
            int minBuf = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            Log.i(TAG, "[audio] getMinBufferSize=" + minBuf);
            if (minBuf <= 0) {
                return false;
            }
            rec = new AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.REMOTE_SUBMIX)
                    .setAudioFormat(new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(rate)
                            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                            .build())
                    .setBufferSizeInBytes(minBuf * 2)
                    .build();
            if (rec.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "[audio] not initialized, state=" + rec.getState());
                return false;
            }
            rec.startRecording();
            Log.i(TAG, "[audio] recording started");

            short[] buf = new short[2048];
            int totalSamples = 0;
            int nonZero = 0;
            long deadline = SystemClock.elapsedRealtime() + 1500;
            while (SystemClock.elapsedRealtime() < deadline) {
                int n = rec.read(buf, 0, buf.length);
                if (n > 0) {
                    totalSamples += n;
                    for (int i = 0; i < n; i++) {
                        if (buf[i] != 0) {
                            nonZero++;
                        }
                    }
                }
            }
            Log.i(TAG, "[audio] samples=" + totalSamples + " nonZero=" + nonZero);
            // Silence is expected when nothing is playing; reading frames at all
            // already proves the privileged source opened.
            return totalSamples > 0;
        } catch (Throwable t) {
            Log.e(TAG, "[audio] failed", t);
            return false;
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

    // ---------------------------------------------------------------- input --

    private static boolean testInput() {
        Log.i(TAG, "[input] start");
        try {
            Object im = inputManager();
            if (im == null) {
                Log.e(TAG, "[input] InputManager unavailable");
                return false;
            }
            long now = SystemClock.uptimeMillis();
            MotionEvent down = MotionEvent.obtain(now, now,
                    MotionEvent.ACTION_DOWN, 400f, 700f, 0);
            boolean downOk = inject(im, down);
            down.recycle();

            MotionEvent up = MotionEvent.obtain(now, now + 40,
                    MotionEvent.ACTION_UP, 400f, 700f, 0);
            boolean upOk = inject(im, up);
            up.recycle();

            Log.i(TAG, "[input] down=" + downOk + " up=" + upOk);
            return downOk && upOk;
        } catch (Throwable t) {
            Log.e(TAG, "[input] failed", t);
            return false;
        }
    }

    /**
     * Android 14+ moved the injector to InputManagerGlobal; the old
     * InputManager.getInstance() now throws. Try the new singleton first.
     */
    private static Object inputManager() {
        String[] classes = {
                "android.hardware.input.InputManagerGlobal",
                "android.hardware.input.InputManager",
        };
        for (String cn : classes) {
            try {
                Class<?> c = Class.forName(cn);
                Method getInstance = c.getMethod("getInstance");
                getInstance.setAccessible(true);
                Object im = getInstance.invoke(null);
                if (im != null) {
                    Log.i(TAG, "[input] using " + cn);
                    return im;
                }
            } catch (Throwable t) {
                Log.w(TAG, "[input] " + cn + " unavailable: " + t);
            }
        }
        return null;
    }

    private static boolean inject(Object im, InputEvent ev) {
        try {
            Method m = im.getClass().getMethod("injectInputEvent",
                    InputEvent.class, int.class);
            m.setAccessible(true);
            Object r = m.invoke(im, ev, 0);
            return Boolean.TRUE.equals(r);
        } catch (Throwable t) {
            Log.e(TAG, "[input] inject failed", t);
            return false;
        }
    }

    private RootHelper() {
    }
}

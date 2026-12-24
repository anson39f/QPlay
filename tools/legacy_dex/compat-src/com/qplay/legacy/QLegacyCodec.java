package com.qplay.legacy;

import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.WeakHashMap;

/**
 * MediaCodec 在老系统上的兼容层。SDK 的视频解码（VideoPlayerV2）是按 API 21 的异步回调模式写的，
 * 音频解码用了 API 21 的 getInputBuffer/getOutputBuffer。这里：
 *
 *   - setCallback（API 21）：老系统上记下回调，start() 之后起一个轮询线程，用同步接口
 *     dequeueInputBuffer / dequeueOutputBuffer 把事件喂给同一个回调对象；
 *   - getInputBuffer / getOutputBuffer（API 21）：从 getInputBuffers()/getOutputBuffers() 里取，
 *     并按新接口的约定摆好 position/limit；
 *   - releaseOutputBuffer(index, 时间戳)（API 21）：退化成「立即渲染」；
 *   - setParameters（API 19）：老系统上忽略（SDK 只用它设 operating-rate 提示）；
 *   - setOutputSurface（API 23）：老系统换不了输出面。目标就是 configure 时那块 → 什么都不做；
 *     否则抛 IllegalStateException —— SDK 会把播放器标成出错，下次送画面时整个重建解码器
 *     （CastManager 的既有逻辑），效果等同于换面，只是要等下一个关键帧。
 *
 * 系统够新（各方法对应的 API 级别）时一律原样转调真接口。
 */
public final class QLegacyCodec {
    private QLegacyCodec() {}

    static final String TAG = "QLegacyCodec";
    static final int SDK = Build.VERSION.SDK_INT;

    static final class CodecState {
        MediaCodec.Callback callback;
        Handler handler;
        Surface surface;
        Pump pump;
        ByteBuffer[] inputs;
        ByteBuffer[] outputs;
        /** 最近一次 dequeueOutputBuffer 给出的 {offset, size}，按下标存，给 getOutputBuffer 摆 position/limit 用。 */
        final int[][] lastOut = new int[64][];
    }

    private static final WeakHashMap<MediaCodec, CodecState> STATES = new WeakHashMap<MediaCodec, CodecState>();

    static CodecState state(MediaCodec codec, boolean create) {
        synchronized (STATES) {
            CodecState s = STATES.get(codec);
            if (s == null && create) {
                s = new CodecState();
                STATES.put(codec, s);
            }
            return s;
        }
    }

    // ---------- 生命周期（X 规则：SDK 里的调用无条件走这里） ----------

    public static void configure(MediaCodec codec, MediaFormat format, Surface surface, MediaCrypto crypto, int flags) {
        codec.configure(format, surface, crypto, flags);
        if (SDK < 23) state(codec, true).surface = surface;
    }

    public static void start(MediaCodec codec) {
        codec.start();
        if (SDK >= 21) return;
        CodecState s = state(codec, true);
        synchronized (s) {
            s.inputs = null;
            s.outputs = null;
            if (s.callback != null && s.pump == null) {
                s.pump = new Pump(codec, s);
                s.pump.start();
            }
        }
    }

    public static void stop(MediaCodec codec) {
        stopPump(codec);
        codec.stop();
    }

    public static void release(MediaCodec codec) {
        stopPump(codec);
        codec.release();
        synchronized (STATES) {
            STATES.remove(codec);
        }
    }

    static void stopPump(MediaCodec codec) {
        if (SDK >= 21) return;
        CodecState s = state(codec, false);
        if (s == null) return;
        Pump p;
        synchronized (s) {
            p = s.pump;
            s.pump = null;
        }
        if (p != null) p.quit();
    }

    // ---------- 回调（M 规则：只在系统没有这些方法时才改写到这里） ----------

    public static void setCallback(MediaCodec codec, MediaCodec.Callback cb) {
        setCallback(codec, cb, null);
    }

    public static void setCallback(MediaCodec codec, MediaCodec.Callback cb, Handler handler) {
        if (SDK >= 23) {
            codec.setCallback(cb, handler);
        } else if (SDK >= 21) {
            // 21/22 只有单参数版本，回调跑在解码器自己的线程上
            codec.setCallback(cb);
        } else {
            CodecState s = state(codec, true);
            s.callback = cb;
            s.handler = handler;
        }
    }

    public static ByteBuffer getInputBuffer(MediaCodec codec, int index) {
        if (SDK >= 21) return codec.getInputBuffer(index);
        CodecState s = state(codec, true);
        ByteBuffer[] in = s.inputs;
        if (in == null || index >= in.length) {
            in = codec.getInputBuffers();
            s.inputs = in;
        }
        ByteBuffer b = in[index];
        b.clear();
        return b;
    }

    public static ByteBuffer getOutputBuffer(MediaCodec codec, int index) {
        if (SDK >= 21) return codec.getOutputBuffer(index);
        CodecState s = state(codec, true);
        ByteBuffer[] out = s.outputs;
        if (out == null || index >= out.length) {
            out = codec.getOutputBuffers();
            s.outputs = out;
        }
        ByteBuffer b = out[index];
        int[] range = index < s.lastOut.length ? s.lastOut[index] : null;
        b.clear();
        if (range != null) {
            b.position(range[0]);
            b.limit(range[0] + range[1]);
        }
        return b;
    }

    /** SDK 里同步模式的 dequeueOutputBuffer（音频解码）：记下 offset/size，并处理「输出缓冲区换了」。 */
    public static int dequeueOutputBuffer(MediaCodec codec, MediaCodec.BufferInfo info, long timeoutUs) {
        int index = codec.dequeueOutputBuffer(info, timeoutUs);
        if (SDK < 21) noteOutput(state(codec, true), index, info);
        return index;
    }

    static void noteOutput(CodecState s, int index, MediaCodec.BufferInfo info) {
        if (index == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
            s.outputs = null;
        } else if (index >= 0 && index < s.lastOut.length) {
            s.lastOut[index] = new int[] {info.offset, info.size};
        }
    }

    public static void releaseOutputBuffer(MediaCodec codec, int index, long renderTimestampNs) {
        if (SDK >= 21) codec.releaseOutputBuffer(index, renderTimestampNs);
        else codec.releaseOutputBuffer(index, true);
    }

    public static void setParameters(MediaCodec codec, Bundle params) {
        if (SDK >= 19) codec.setParameters(params);
    }

    public static void setOutputSurface(MediaCodec codec, Surface surface) {
        if (SDK >= 23) {
            codec.setOutputSurface(surface);
            return;
        }
        CodecState s = state(codec, false);
        if (s != null && s.surface == surface) return;
        throw new IllegalStateException("setOutputSurface 需要 Android 6.0；当前 API " + SDK + "，交给调用方重建解码器");
    }

    // ---------- 轮询线程：把同步接口的事件翻译成异步回调 ----------

    static final class Pump extends Thread {
        private final MediaCodec codec;
        private final CodecState s;
        private volatile boolean running = true;

        Pump(MediaCodec codec, CodecState s) {
            super("qlegacy-codec-pump");
            this.codec = codec;
            this.s = s;
        }

        void quit() {
            running = false;
            if (Thread.currentThread() == this) return;
            interrupt();
            try {
                join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        private void deliver(Runnable r) {
            Handler h = s.handler;
            if (h != null) {
                h.post(r);
                return;
            }
            try {
                r.run();
            } catch (Throwable t) {
                // 回调里抛出来的异常不能把轮询线程带崩（未捕获异常会杀掉整个进程）
                Log.e(TAG, "解码回调抛出异常", t);
            }
        }

        @Override
        public void run() {
            final MediaCodec.Callback cb = s.callback;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running) {
                try {
                    // 输入：拿到一个空闲下标就交给回调，回调（或它转交的线程）负责 queueInputBuffer
                    final int in = codec.dequeueInputBuffer(0);
                    if (in >= 0 && running) {
                        deliver(new Runnable() {
                            @Override
                            public void run() {
                                cb.onInputBufferAvailable(codec, in);
                            }
                        });
                    }
                    // 输出：短暂等待，兼作本循环的节流
                    final int out = codec.dequeueOutputBuffer(info, 10000);
                    if (!running) break;
                    if (out >= 0) {
                        noteOutput(s, out, info);
                        final MediaCodec.BufferInfo copy = new MediaCodec.BufferInfo();
                        copy.set(info.offset, info.size, info.presentationTimeUs, info.flags);
                        deliver(new Runnable() {
                            @Override
                            public void run() {
                                cb.onOutputBufferAvailable(codec, out, copy);
                            }
                        });
                    } else if (out == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) {
                        s.outputs = null;
                    } else if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        final MediaFormat f = codec.getOutputFormat();
                        deliver(new Runnable() {
                            @Override
                            public void run() {
                                cb.onOutputFormatChanged(codec, f);
                            }
                        });
                    }
                } catch (final IllegalStateException e) {
                    if (!running) break;
                    // 解码器出错或已被停掉：按异步模式的约定报一次 onError，然后退出
                    Log.w(TAG, "轮询线程遇到解码器异常，上报 onError 后退出: " + e);
                    deliver(new Runnable() {
                        @Override
                        public void run() {
                            cb.onError(codec, newCodecException(String.valueOf(e)));
                        }
                    });
                    break;
                } catch (Throwable t) {
                    Log.e(TAG, "轮询线程异常退出", t);
                    break;
                }
            }
        }
    }

    /** CodecException 在真系统上没有公开构造方法；老系统上用的是 polyfill-src 里那个带 (String) 构造的垫片。 */
    static MediaCodec.CodecException newCodecException(String message) {
        try {
            return (MediaCodec.CodecException) Class.forName("android.media.MediaCodec$CodecException")
                    .getConstructor(String.class).newInstance(message);
        } catch (Throwable t) {
            return null;
        }
    }
}

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.security.keystore.KeyGenParameterSpec;
import android.util.Range;

import com.qplay.legacy.QFuture;
import com.qplay.legacy.QLegacy;
import com.qplay.legacy.QLegacyCodec;
import com.qplay.legacy.QLegacyKeys;

import java.io.File;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.security.AlgorithmParameters;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.ECPublicKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class CompatTest {
    static int pass, fail;

    static void t(String name, Callable<Object> c) {
        try {
            Object r = c.call();
            if (r instanceof String && ((String) r).startsWith("!")) { fail++; System.out.println("FAIL " + name + " -> " + r); }
            else { pass++; System.out.println("PASS " + name + " -> " + r); }
        } catch (Throwable e) {
            fail++;
            System.out.println("FAIL " + name + " -> " + e);
            StackTraceElement[] st = e.getStackTrace();
            for (int i = 0; i < Math.min(5, st.length); i++) System.out.println("       at " + st[i]);
            if (e.getCause() != null) System.out.println("       cause: " + e.getCause());
        }
    }

    static String check(boolean ok, String detail) { return (ok ? "" : "!") + detail; }

    public static void main(String[] args) throws Exception {
        System.out.println("API " + android.os.Build.VERSION.SDK_INT + " " + android.os.Build.VERSION.RELEASE);

        // ---------- QFuture ----------
        t("QFuture.supplyAsync + get(timeout)", () -> {
            QFuture<Integer> f = QFuture.supplyAsync(new Supplier<Integer>() { public Integer get() { return 42; } });
            return check(f.get(500, TimeUnit.MILLISECONDS) == 42, "42");
        });
        t("QFuture.get 超时", () -> {
            QFuture<Integer> f = QFuture.supplyAsync(new Supplier<Integer>() { public Integer get() {
                try { Thread.sleep(400); } catch (InterruptedException e) { } return 7; } });
            try { f.get(50, TimeUnit.MILLISECONDS); return "!没有超时"; } catch (TimeoutException e) { }
            return check(f.get(2, TimeUnit.SECONDS) == 7, "先超时，后拿到 7");
        });
        t("QFuture.completedFuture 之后 complete/completeExceptionally 不生效", () -> {
            QFuture<Boolean> f = QFuture.completedFuture(false);
            boolean a = f.completeExceptionally(new RuntimeException("x")), b = f.complete(true);
            return check(!a && !b && !f.get() && f.isDone(), "保持 false");
        });
        t("QFuture.supplyAsync 抛异常 → ExecutionException", () -> {
            QFuture<Integer> f = QFuture.supplyAsync(new Supplier<Integer>() { public Integer get() { throw new IllegalStateException("boom"); } });
            try { f.get(1, TimeUnit.SECONDS); return "!没抛"; } catch (java.util.concurrent.ExecutionException e) { return "cause=" + e.getCause(); }
        });

        // ---------- java.util 辅助 ----------
        t("threadLocalWithInitial", () -> {
            final AtomicInteger n = new AtomicInteger();
            final ThreadLocal tl = QLegacy.threadLocalWithInitial(new Supplier() { public Object get() { return "v" + n.incrementAndGet(); } });
            final Object[] other = new Object[1];
            Object a = tl.get(), b = tl.get();
            Thread th = new Thread() { public void run() { other[0] = tl.get(); } }; th.start(); th.join();
            return check(a == b && "v1".equals(a) && "v2".equals(other[0]), a + "/" + other[0]);
        });
        t("mapComputeIfAbsent / mapPutIfAbsent / iterableForEach", () -> {
            Map<String, Object> m = new HashMap<String, Object>(), cm = new ConcurrentHashMap<String, Object>();
            final AtomicInteger calls = new AtomicInteger();
            Function fn = new Function() { public Object apply(Object k) { calls.incrementAndGet(); return k + "!"; } };
            Object a = QLegacy.mapComputeIfAbsent(m, "k", fn), b = QLegacy.mapComputeIfAbsent(m, "k", fn);
            Object c = QLegacy.mapComputeIfAbsent(cm, "k", fn), d = QLegacy.mapComputeIfAbsent(cm, "k", fn);
            Object p1 = QLegacy.mapPutIfAbsent(m, "p", 1), p2 = QLegacy.mapPutIfAbsent(m, "p", 2);
            final List<Object> seen = new ArrayList<Object>();
            QLegacy.iterableForEach(Arrays.asList(1, 2, 3), new Consumer() { public void accept(Object o) { seen.add(o); } });
            boolean ok = "k!".equals(a) && a == b && "k!".equals(c) && c == d && calls.get() == 2 && p1 == null && Integer.valueOf(1).equals(p2)
                    && Integer.valueOf(1).equals(m.get("p")) && seen.size() == 3;
            return check(ok, "calls=" + calls + " seen=" + seen);
        });
        t("Range 垫片", () -> { Range<Integer> r = new Range<Integer>(1, 5); return check(r.getLower() == 1 && r.getUpper() == 5 && r.contains(3), r.toString()); });

        // ---------- 认证密钥：照着 SDK KeyNegotiator 的调用顺序走一遍 ----------
        final File dir = new File("/data/local/tmp/qkeys_test");
        QLegacyKeys.setDirForTest(dir);
        final String alias = "auth_key_测试";
        final byte[] msg = "hello iccoa".getBytes("UTF-8");
        final ECPublicKey[] pub = new ECPublicKey[1];
        t("generateAuthenticationPublicKey（KeyPairGenerator EC/AndroidKeyStore + KeyGenParameterSpec）", () -> {
            KeyPairGenerator kpg = QLegacyKeys.keyPairGeneratorGetInstance("EC", "AndroidKeyStore");
            kpg.initialize(new KeyGenParameterSpec.Builder(alias, 12).setAlgorithmParameterSpec(new ECGenParameterSpec("secp256r1")).setDigests("SHA-256").build());
            pub[0] = (ECPublicKey) kpg.generateKeyPair().getPublic();
            return kpg.getClass().getName() + " order=" + pub[0].getParams().getOrder().bitLength();
        });
        t("getAuthPk（新开一个 KeyStore 实例读回公钥 = 落盘了）", () -> {
            KeyStore ks = QLegacyKeys.keyStoreGetInstance("AndroidKeyStore");
            ks.load(null);
            KeyStore.Entry e = ks.getEntry(alias, null);
            if (!(e instanceof KeyStore.PrivateKeyEntry)) return "!entry=" + e;
            ECPublicKey p = (ECPublicKey) ((KeyStore.PrivateKeyEntry) e).getCertificate().getPublicKey();
            return check(p.getW().equals(pub[0].getW()), ks.getClass().getName() + " 公钥一致");
        });
        final byte[][] sig = new byte[1][];
        t("generateSign（ks.getKey 取私钥签名）+ 用公钥验签", () -> {
            KeyStore ks = QLegacyKeys.keyStoreGetInstance("AndroidKeyStore");
            ks.load(null);
            PrivateKey key = (PrivateKey) ks.getKey(alias, null);
            Signature s = Signature.getInstance("SHA256withECDSA"); s.initSign(key); s.update(msg); sig[0] = s.sign();
            Signature v = Signature.getInstance("SHA256withECDSA"); v.initVerify(pub[0]); v.update(msg);
            return check(v.verify(sig[0]), "sigLen=" + sig[0].length);
        });
        t("decodePublicKey（AlgorithmParameters EC + KeyFactory）还原出的公钥能验同一个签名", () -> {
            AlgorithmParameters para = QLegacyKeys.algorithmParametersGetInstance("EC");
            para.init(new ECGenParameterSpec("secp256r1"));
            ECParameterSpec spec = para.getParameterSpec(ECParameterSpec.class);
            ECPoint w = new ECPoint(new BigInteger(1, pub[0].getW().getAffineX().toByteArray()), new BigInteger(1, pub[0].getW().getAffineY().toByteArray()));
            ECPublicKey decoded = (ECPublicKey) KeyFactory.getInstance("EC").generatePublic(new ECPublicKeySpec(w, spec));
            Signature v = Signature.getInstance("SHA256withECDSA"); v.initVerify(decoded); v.update(msg);
            return check(v.verify(sig[0]) && spec.getOrder().bitLength() == 256, para.getClass().getName());
        });
        t("deleteAuthKeyAlias 后条目消失", () -> {
            KeyStore ks = QLegacyKeys.keyStoreGetInstance("AndroidKeyStore");
            ks.load(null);
            boolean before = ks.containsAlias(alias);
            ks.deleteEntry(alias);
            return check(before && !ks.containsAlias(alias) && ks.getEntry(alias, null) == null && ks.getKey(alias, null) == null, "before=" + before);
        });

        // ---------- AES-GCM：SDK SecurityManager.decrypt 的写法 ----------
        t("AES/GCM 解密用 GCMParameterSpec(128, buf, off, len)", () -> {
            SecretKeySpec key = new SecretKeySpec(new byte[16], "AES");
            Cipher enc = Cipher.getInstance("AES/GCM/NoPadding");
            enc.init(1, key, java.security.SecureRandom.getInstance("SHA1PRNG"));
            byte[] iv = enc.getIV(), ct = enc.doFinal(msg);
            byte[] packet = new byte[4 + iv.length];
            System.arraycopy(iv, 0, packet, 4, iv.length);
            Cipher dec = Cipher.getInstance("AES/GCM/NoPadding");
            dec.init(2, key, new GCMParameterSpec(128, packet, 4, iv.length));
            return check(Arrays.equals(dec.doFinal(ct), msg), "spec 类=" + GCMParameterSpec.class.getSuperclass().getName());
        });

        // ---------- 音频：SDK AudioPlayerV2.createTrack 的写法 ----------
        t("AudioTrack.Builder + AudioAttributes + AudioFormat.Builder（模拟器无音频硬件：只验证走到系统构造方法并按真 Builder 的方式报错）", () -> {
            AudioAttributes aa = new AudioAttributes.Builder().setUsage(1).setContentType(2).build();
            AudioFormat format = new AudioFormat.Builder().setEncoding(2).setSampleRate(48000).setChannelMask(12).build();
            int[] spec = com.qplay.legacy.QAudioSpec.read(format);
            if (spec[0] != 48000 || spec[1] != 12 || spec[2] != 2) return "!格式参数没带过来 " + Arrays.toString(spec);
            int min = AudioTrack.getMinBufferSize(48000, 12, 2);
            try {
                AudioTrack track = new AudioTrack.Builder().setAudioAttributes(aa).setAudioFormat(format).setTransferMode(1).setBufferSizeInBytes(19200).setSessionId(0).build();
                int state = track.getState(), rate = track.getSampleRate(), stream = track.getStreamType();
                int vol = QLegacy.audioTrackSetVolume(track, 0.5f);
                track.play();
                int wrote = QLegacy.audioTrackWrite(track, new byte[19200], 0, 19200, 0);
                QLegacy.audioTrackSetPlaybackParams(track, QLegacy.playbackParamsSetSpeed(QLegacy.audioTrackGetPlaybackParams(track), 1.1f));
                track.stop(); track.release();
                return check(state == 1 && rate == 48000 && stream == 3 && wrote == 19200 && vol == 0, "真的建出来了：state=" + state + " rate=" + rate + " stream=" + stream + " wrote=" + wrote);
            } catch (UnsupportedOperationException e) {
                return check(min < 0, "系统 getMinBufferSize=" + min + "（无音频硬件），Builder 抛 UnsupportedOperationException: " + e.getMessage());
            }
        });
        t("AudioRecord.Builder（同上）", () -> {
            AudioFormat format = new AudioFormat.Builder().setEncoding(2).setSampleRate(16000).setChannelMask(16).build();
            android.media.AudioRecord.Builder b = new android.media.AudioRecord.Builder().setAudioFormat(format).setAudioSource(1).setBufferSizeInBytes(6400);
            android.media.AudioRecord.Builder.class.getDeclaredMethod("setSessionId", Integer.TYPE).invoke(b, 0);
            try { android.media.AudioRecord r = b.build(); int st = r.getState(); r.release(); return check(st == 1, "真的建出来了 state=" + st); }
            catch (UnsupportedOperationException e) { return "Builder 抛 UnsupportedOperationException（SDK 只接这一种）: " + e.getMessage(); }
        });
        t("ArrayMap 垫片", () -> { android.util.ArrayMap<String, Long> m = new android.util.ArrayMap<String, Long>(); m.put("a", 1L); return check(m.get("a") == 1L && m.containsKey("a"), m.toString()); });

        // ---------- 视频：先用系统软编码器编出一段 H.264，再按 SDK VideoPlayerV2 的异步写法解码 ----------
        final int W = 176, H = 144, FRAMES = 24;
        final List<byte[]> units = new ArrayList<byte[]>();
        t("（准备）软编码 " + FRAMES + " 帧 H.264", () -> {
            MediaCodec enc = MediaCodec.createEncoderByType("video/avc");
            MediaFormat f = MediaFormat.createVideoFormat("video/avc", W, H);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 200000); f.setInteger(MediaFormat.KEY_FRAME_RATE, 15);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, 19); f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            enc.start();
            ByteBuffer[] in = enc.getInputBuffers(), out = enc.getOutputBuffers();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int fed = 0; boolean eos = false; long deadline = System.currentTimeMillis() + 20000;
            byte[] yuv = new byte[W * H * 3 / 2];
            while (!eos && System.currentTimeMillis() < deadline) {
                if (fed <= FRAMES) {
                    int i = enc.dequeueInputBuffer(10000);
                    if (i >= 0) {
                        if (fed == FRAMES) { enc.queueInputBuffer(i, 0, 0, fed * 66666L, MediaCodec.BUFFER_FLAG_END_OF_STREAM); }
                        else {
                            for (int k = 0; k < W * H; k++) yuv[k] = (byte) ((k % W + fed * 8) & 0xff);
                            Arrays.fill(yuv, W * H, yuv.length, (byte) (100 + fed));
                            in[i].clear(); in[i].put(yuv); enc.queueInputBuffer(i, 0, yuv.length, fed * 66666L, 0);
                        }
                        fed++;
                    }
                }
                int o = enc.dequeueOutputBuffer(info, 10000);
                if (o == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED) out = enc.getOutputBuffers();
                else if (o >= 0) {
                    if (info.size > 0) { byte[] b = new byte[info.size]; out[o].position(info.offset); out[o].limit(info.offset + info.size); out[o].get(b); units.add(b); }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) eos = true;
                    enc.releaseOutputBuffer(o, false);
                }
            }
            enc.stop(); enc.release();
            return check(units.size() >= FRAMES, "得到 " + units.size() + " 个码流单元，首单元 " + units.get(0).length + " 字节");
        });

        t("异步回调模拟：setCallback + start，按 SDK 写法解码", () -> {
            final LinkedBlockingQueue<byte[]> queue = new LinkedBlockingQueue<byte[]>(units);
            final AtomicInteger inputs = new AtomicInteger(), outputs = new AtomicInteger(), formats = new AtomicInteger(), errors = new AtomicInteger(), badSize = new AtomicInteger();
            final HandlerThread ht = new HandlerThread("VideoSinkInputThread"); ht.start();
            final Handler inputHandler = new Handler(ht.getLooper());
            final MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
            QLegacyCodec.configure(codec, MediaFormat.createVideoFormat("video/avc", W, H), null, null, 0);
            QLegacyCodec.setParameters(codec, new android.os.Bundle());
            QLegacyCodec.setOutputSurface(codec, null);   // 与 configure 时相同（null）→ 不应抛
            QLegacyCodec.setCallback(codec, new MediaCodec.Callback() {
                @Override public void onInputBufferAvailable(final MediaCodec c, final int index) {
                    inputHandler.post(new Runnable() { public void run() {
                        try {
                            byte[] data = queue.poll(3, TimeUnit.SECONDS);   // SDK 也是在这个线程上等数据
                            if (data == null) return;
                            ByteBuffer b = QLegacyCodec.getInputBuffer(c, index);
                            b.clear(); b.limit(data.length); b.put(data);
                            c.queueInputBuffer(index, 0, data.length, inputs.getAndIncrement() * 5L, 0);
                        } catch (Throwable e) { errors.incrementAndGet(); System.out.println("       input err " + e); }
                    } });
                }
                @Override public void onOutputBufferAvailable(MediaCodec c, int index, MediaCodec.BufferInfo info) {
                    if (info.size > 0) {
                        outputs.incrementAndGet();
                        if (QLegacyCodec.getOutputBuffer(c, index).remaining() != info.size) badSize.incrementAndGet();
                    }
                    QLegacyCodec.releaseOutputBuffer(c, index, System.nanoTime());
                }
                @Override public void onError(MediaCodec c, MediaCodec.CodecException e) { errors.incrementAndGet(); System.out.println("       onError " + e); }
                @Override public void onOutputFormatChanged(MediaCodec c, MediaFormat format) { formats.incrementAndGet(); }
            });
            QLegacyCodec.start(codec);
            long deadline = System.currentTimeMillis() + 20000;
            while (outputs.get() < FRAMES - 2 && System.currentTimeMillis() < deadline) Thread.sleep(50);
            boolean pumpAlive = threadAlive("qlegacy-codec-pump");
            inputHandler.removeCallbacksAndMessages(null);
            QLegacyCodec.stop(codec); QLegacyCodec.release(codec); ht.quit();
            Thread.sleep(200);
            boolean pumpGone = !threadAlive("qlegacy-codec-pump");
            boolean ok = outputs.get() >= FRAMES - 2 && errors.get() == 0 && badSize.get() == 0 && formats.get() >= 1 && pumpGone
                    && (android.os.Build.VERSION.SDK_INT >= 21 || pumpAlive);
            return check(ok, "送入 " + inputs + " 个单元，解出 " + outputs + " 帧，格式变化 " + formats + " 次，错误 " + errors
                    + "，缓冲区长度不符 " + badSize + "，运行中轮询线程=" + pumpAlive + "，停止后已退出=" + pumpGone);
        });

        t("setOutputSurface 换成另一块面：老系统应抛 IllegalStateException（交给 SDK 重建解码器）", () -> {
            MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
            QLegacyCodec.configure(codec, MediaFormat.createVideoFormat("video/avc", W, H), null, null, 0);
            android.graphics.SurfaceTexture st = new android.graphics.SurfaceTexture(0);
            android.view.Surface other = new android.view.Surface(st);
            try { QLegacyCodec.setOutputSurface(codec, other); return android.os.Build.VERSION.SDK_INT >= 23 ? "新系统直接换面" : "!没有抛异常"; }
            catch (IllegalStateException e) { return "抛出 " + e.getClass().getSimpleName(); }
            finally { QLegacyCodec.release(codec); other.release(); st.release(); }
        });

        t("同步模式（音频解码的写法）：dequeueOutputBuffer + getOutputBuffer 的 position/limit", () -> {
            MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
            QLegacyCodec.configure(codec, MediaFormat.createVideoFormat("video/avc", W, H), null, null, 0);
            QLegacyCodec.start(codec);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            int fed = 0, got = 0, bad = 0; long deadline = System.currentTimeMillis() + 20000;
            while (got < 5 && System.currentTimeMillis() < deadline) {
                if (fed < units.size()) {
                    int i = codec.dequeueInputBuffer(10000);
                    if (i >= 0) { byte[] d = units.get(fed++); ByteBuffer b = QLegacyCodec.getInputBuffer(codec, i); b.clear(); b.limit(d.length); b.put(d); codec.queueInputBuffer(i, 0, d.length, fed, 0); }
                }
                int o = QLegacyCodec.dequeueOutputBuffer(codec, info, 10000);
                if (o >= 0) {
                    if (info.size > 0) { got++; ByteBuffer ob = QLegacyCodec.getOutputBuffer(codec, o); if (ob.remaining() != info.size || ob.position() != info.offset) bad++; }
                    codec.releaseOutputBuffer(o, false);
                }
            }
            QLegacyCodec.stop(codec); QLegacyCodec.release(codec);
            return check(got >= 5 && bad == 0, "解出 " + got + " 帧，每帧 " + info.size + " 字节，position/limit 不符 " + bad);
        });

        System.out.println("==== 通过 " + pass + "，失败 " + fail + " ====");
        System.exit(fail == 0 ? 0 : 1);
    }

    static boolean threadAlive(String name) {
        for (Thread th : Thread.getAllStackTraces().keySet()) if (th.getName().equals(name) && th.isAlive()) return true;
        return false;
    }
}

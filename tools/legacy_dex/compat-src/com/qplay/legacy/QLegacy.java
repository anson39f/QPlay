package com.qplay.legacy;

import android.animation.Animator;
import android.app.Activity;
import android.content.ContentResolver;
import android.hardware.usb.UsbDevice;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.media.PlaybackParams;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.StatFs;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.ViewGroup;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.nio.charset.Charset;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 老安卓（API 16~20）兼容垫片：LegacyDexRewriter 按 rules.txt 把「目标系统没有的框架调用」
 * 改写成这里的静态方法。约定：
 *   - 原来是实例调用的，接收者是第一个参数，其余参数和返回值不变；
 *   - 系统够新就原样转调真接口，行为与改写前一致；不够新才走降级实现；
 *   - 每个方法都要能在 Dalvik 上通过校验：高版本接口只出现在 SDK_INT 判断之后的分支里
 *     （Dalvik 对解析不到的调用是运行到才抛错，不影响整个类加载）。
 * 本类自身不会被改写（改写只处理 APK 原有的 dex，兼容 dex 是改写后才并进去的）。
 */
public final class QLegacy {
    private QLegacy() {}

    static final int SDK = Build.VERSION.SDK_INT;

    // ---------- java.* ----------

    /** java.nio.charset.StandardCharsets 是 API 19 才有的类。 */
    public static final Charset UTF_8 = Charset.forName("UTF-8");
    public static final Charset US_ASCII = Charset.forName("US-ASCII");
    public static final Charset ISO_8859_1 = Charset.forName("ISO-8859-1");
    public static final Charset UTF_16 = Charset.forName("UTF-16");
    public static final Charset UTF_16BE = Charset.forName("UTF-16BE");
    public static final Charset UTF_16LE = Charset.forName("UTF-16LE");

    public static boolean objectsEquals(Object a, Object b) {
        return a == b || (a != null && a.equals(b));
    }

    public static String objectsToString(Object o) {
        return String.valueOf(o);
    }

    public static String objectsToString(Object o, String nullDefault) {
        return o != null ? o.toString() : nullDefault;
    }

    public static int objectsHashCode(Object o) {
        return o != null ? o.hashCode() : 0;
    }

    public static int objectsHash(Object[] values) {
        return java.util.Arrays.hashCode(values);
    }

    public static Object requireNonNull(Object o) {
        if (o == null) throw new NullPointerException();
        return o;
    }

    public static Object requireNonNull(Object o, String message) {
        if (o == null) throw new NullPointerException(message);
        return o;
    }

    public static void addSuppressed(Throwable self, Throwable suppressed) {
        if (SDK >= 19) self.addSuppressed(suppressed);
    }

    public static int integerHashCode(int value) {
        return value;
    }

    /** ThreadLocal.withInitial（API 26）。新老系统都用这个实现，行为一致。 */
    public static ThreadLocal threadLocalWithInitial(final Supplier supplier) {
        return new ThreadLocal() {
            @Override
            protected Object initialValue() {
                return supplier.get();
            }
        };
    }

    /** Map.computeIfAbsent（API 24）。 */
    @SuppressWarnings("unchecked")
    public static Object mapComputeIfAbsent(Map map, Object key, Function fn) {
        if (SDK >= 24) return map.computeIfAbsent(key, fn);
        Object v = map.get(key);
        if (v != null) return v;
        Object created = fn.apply(key);
        if (created == null) return null;
        if (map instanceof ConcurrentMap) {
            Object raced = ((ConcurrentMap) map).putIfAbsent(key, created);
            return raced != null ? raced : created;
        }
        map.put(key, created);
        return created;
    }

    /** Map.putIfAbsent（API 24）。 */
    @SuppressWarnings("unchecked")
    public static Object mapPutIfAbsent(Map map, Object key, Object value) {
        if (map instanceof ConcurrentMap) return ((ConcurrentMap) map).putIfAbsent(key, value);
        Object v = map.get(key);
        if (v == null) v = map.put(key, value);
        return v;
    }

    /** Iterable.forEach（API 24）。 */
    @SuppressWarnings("unchecked")
    public static void iterableForEach(Iterable it, Consumer action) {
        for (Object o : it) action.accept(o);
    }

    /** android.system.OsConstants.EINVAL（API 21）；Linux 上恒为 22。 */
    public static final int EINVAL = 22;

    // ---------- android.app / android.view ----------

    public static boolean isDestroyed(Activity a) {
        if (SDK >= 17) return a.isDestroyed();
        // 4.1 没有这个状态位；isFinishing 覆盖了绝大多数「别再碰这个 Activity」的场景。
        return a.isFinishing();
    }

    public static void getRealMetrics(Display d, DisplayMetrics out) {
        if (SDK >= 17) d.getRealMetrics(out);
        else d.getMetrics(out);
    }

    public static void setMarginStart(ViewGroup.MarginLayoutParams lp, int start) {
        if (SDK >= 17) lp.setMarginStart(start);
        else lp.leftMargin = start;
    }

    public static void setMarginEnd(ViewGroup.MarginLayoutParams lp, int end) {
        if (SDK >= 17) lp.setMarginEnd(end);
        else lp.rightMargin = end;
    }

    public static void animatorPause(Animator a) {
        if (SDK >= 19) a.pause();
    }

    public static void animatorResume(Animator a) {
        if (SDK >= 19) a.resume();
    }

    public static void evaluateJavascript(WebView w, String script, ValueCallback<String> cb) {
        if (SDK >= 19) {
            w.evaluateJavascript(script, cb);
        } else {
            w.loadUrl("javascript:" + script);
            if (cb != null) cb.onReceiveValue(null);
        }
    }

    // ---------- android.hardware.usb：UsbDevice 的字符串描述符（API 21） ----------

    /**
     * 老系统的 UsbDevice 不带厂商/产品/序列号字符串。SDK 用它们判断「是不是手机」，三个里有一个为 null
     * 就直接忽略该设备，所以这里必须给出非 null 值：优先从 sysfs 读真值，读不到给占位串。
     */
    static String usbString(UsbDevice d, String attr, String fallback) {
        try {
            // getDeviceName() 形如 /dev/bus/usb/001/004 → 总线 1、设备号 4
            String[] parts = d.getDeviceName().split("/");
            int bus = Integer.parseInt(parts[parts.length - 2]);
            int dev = Integer.parseInt(parts[parts.length - 1]);
            File[] nodes = new File("/sys/bus/usb/devices").listFiles();
            if (nodes != null) {
                for (File n : nodes) {
                    String b = readLine(new File(n, "busnum"));
                    String v = readLine(new File(n, "devnum"));
                    if (b == null || v == null) continue;
                    if (Integer.parseInt(b) == bus && Integer.parseInt(v) == dev) {
                        String s = readLine(new File(n, attr));
                        if (s != null && s.length() > 0) return s;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 读不到就用占位串
        }
        return fallback;
    }

    static String readLine(File f) {
        try {
            BufferedReader r = new BufferedReader(new FileReader(f));
            try {
                String s = r.readLine();
                return s == null ? null : s.trim();
            } finally {
                r.close();
            }
        } catch (Throwable t) {
            return null;
        }
    }

    public static String usbManufacturerName(UsbDevice d) {
        if (SDK >= 21) return d.getManufacturerName();
        return usbString(d, "manufacturer", String.format("USB-%04x", d.getVendorId()));
    }

    public static String usbProductName(UsbDevice d) {
        if (SDK >= 21) return d.getProductName();
        return usbString(d, "product", String.format("USB-%04x:%04x", d.getVendorId(), d.getProductId()));
    }

    public static String usbSerialNumber(UsbDevice d) {
        if (SDK >= 21) return d.getSerialNumber();
        return usbString(d, "serial", "unknown");
    }

    /** UsbDevice.getConfigurationCount（API 21）：老系统拿不到配置描述符，报 0 让调用方跳过按配置名的匹配。 */
    public static int usbConfigurationCount(UsbDevice d) {
        return SDK >= 21 ? d.getConfigurationCount() : 0;
    }

    // ---------- android.media：音频 ----------

    /** AudioTrack.setVolume（API 21）。 */
    @SuppressWarnings("deprecation")
    public static int audioTrackSetVolume(AudioTrack t, float gain) {
        return SDK >= 21 ? t.setVolume(gain) : t.setStereoVolume(gain, gain);
    }

    /** AudioTrack.write(byte[], off, len, 阻塞模式)（API 23）：老系统只有阻塞写。 */
    public static int audioTrackWrite(AudioTrack t, byte[] data, int offset, int size, int writeMode) {
        return SDK >= 23 ? t.write(data, offset, size, writeMode) : t.write(data, offset, size);
    }

    /** AudioTrack.getPlaybackParams（API 23）：老系统没有变速播放，返回 null，配套的两个方法都按空操作处理。 */
    public static PlaybackParams audioTrackGetPlaybackParams(AudioTrack t) {
        return SDK >= 23 ? t.getPlaybackParams() : null;
    }

    public static void audioTrackSetPlaybackParams(AudioTrack t, PlaybackParams p) {
        if (SDK >= 23 && p != null) t.setPlaybackParams(p);
    }

    public static PlaybackParams playbackParamsSetSpeed(PlaybackParams p, float speed) {
        return SDK >= 23 && p != null ? p.setSpeed(speed) : p;
    }

    /** AudioManager.generateAudioSessionId（API 21）：0 = 建 AudioTrack 时由系统分配。 */
    public static int generateAudioSessionId(AudioManager am) {
        return SDK >= 21 ? am.generateAudioSessionId() : 0;
    }

    // ---------- android.os ----------

    public static boolean quitSafely(HandlerThread t) {
        return SDK >= 18 ? t.quitSafely() : t.quit();
    }

    public static void quitSafely(Looper l) {
        if (SDK >= 18) l.quitSafely();
        else l.quit();
    }

    /** Handler.hasCallbacks(Runnable)：API 29 才公开，之前是隐藏方法，更老的系统可能没有。 */
    public static boolean hasCallbacks(Handler h, Runnable r) {
        try {
            return h.hasCallbacks(r);
        } catch (Throwable t) {
            return false;
        }
    }

    public static long getAvailableBytes(StatFs s) {
        if (SDK >= 18) return s.getAvailableBytes();
        return (long) s.getAvailableBlocks() * (long) s.getBlockSize();
    }

    public static long getTotalBytes(StatFs s) {
        if (SDK >= 18) return s.getTotalBytes();
        return (long) s.getBlockCount() * (long) s.getBlockSize();
    }

    // ---------- android.provider.Settings.Global（API 17）：4.1 上这些键在 Secure / System 里 ----------

    public static int globalGetInt(ContentResolver cr, String name, int def) {
        if (SDK >= 17) return Settings.Global.getInt(cr, name, def);
        int v = Settings.Secure.getInt(cr, name, Integer.MIN_VALUE);
        if (v != Integer.MIN_VALUE) return v;
        return Settings.System.getInt(cr, name, def);
    }

    public static int globalGetInt(ContentResolver cr, String name) throws Settings.SettingNotFoundException {
        if (SDK >= 17) return Settings.Global.getInt(cr, name);
        try {
            return Settings.Secure.getInt(cr, name);
        } catch (Settings.SettingNotFoundException e) {
            return Settings.System.getInt(cr, name);
        }
    }

    public static String globalGetString(ContentResolver cr, String name) {
        if (SDK >= 17) return Settings.Global.getString(cr, name);
        String v = Settings.Secure.getString(cr, name);
        return v != null ? v : Settings.System.getString(cr, name);
    }

    // ---------- android.content ----------

    /**
     * Context.getNoBackupFilesDir（API 21）。老系统没有云备份，也就没有「不备份目录」这个概念，
     * 用应用私有数据目录下的同名目录（与新系统的实际路径一致）。
     */
    public static File getNoBackupFilesDir(android.content.Context c) {
        if (SDK >= 21) return c.getNoBackupFilesDir();
        File dir = new File(c.getFilesDir().getParentFile(), "no_backup");
        if (!dir.isDirectory()) dir.mkdirs();
        return dir;
    }

    /** Display.getRealSize（API 17）：老系统退回 getSize（不含系统栏占用的那部分，4.1 上拿不到更准的）。 */
    @SuppressWarnings("deprecation")
    public static void getRealSize(android.view.Display d, android.graphics.Point out) {
        if (SDK >= 17) d.getRealSize(out);
        else d.getSize(out);
    }
}

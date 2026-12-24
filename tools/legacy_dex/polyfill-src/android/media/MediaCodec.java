// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.media;

/**
 * 只是为了能编译出下面两个嵌套类；MediaCodec 本身 API 16 就有，外层这个类不进 dex（见 DROP.txt）。
 */
public class MediaCodec {
    /** API 21。QLegacyCodec 在老系统上用轮询线程模拟异步回调，回调对象就是它的子类。 */
    public abstract static class Callback {
        public Callback() {}
        public abstract void onInputBufferAvailable(MediaCodec codec, int index);
        public abstract void onOutputBufferAvailable(MediaCodec codec, int index, BufferInfo info);
        public abstract void onError(MediaCodec codec, CodecException e);
        public abstract void onOutputFormatChanged(MediaCodec codec, MediaFormat format);
    }

    /** API 21。 */
    public static final class CodecException extends IllegalStateException {
        public CodecException(String message) { super(message); }
        public boolean isTransient() { return false; }
        public boolean isRecoverable() { return false; }
        public int getErrorCode() { return 0; }
        public String getDiagnosticInfo() { return String.valueOf(getMessage()); }
    }

    public static final class BufferInfo {}
}

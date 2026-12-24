// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.media;

/** 只是为了能编译下面的 Builder；AudioRecord 本身 API 3 就有，外层这个类不进 dex（见 DROP.txt）。 */
public class AudioRecord {
    public AudioRecord(int audioSource, int sampleRateInHz, int channelConfig, int audioFormat, int bufferSizeInBytes) {}

    /** API 23。 */
    public static class Builder {
        private AudioFormat format;
        private int source;        // 0 = MediaRecorder.AudioSource.DEFAULT
        private int bufferSize;

        public Builder() {}
        public Builder setAudioSource(int source) { this.source = source; return this; }
        public Builder setAudioFormat(AudioFormat format) { this.format = format; return this; }
        public Builder setBufferSizeInBytes(int bufferSizeInBytes) { this.bufferSize = bufferSizeInBytes; return this; }

        /** 真系统上是隐藏方法，SDK 用反射调。老接口建 AudioRecord 时指定不了会话号，这里收下但不用。 */
        public Builder setSessionId(int sessionId) { return this; }

        public AudioRecord build() {
            int[] f = format != null ? com.qplay.legacy.QAudioSpec.read(format) : new int[] {44100, 16, 2};
            int size = bufferSize > 0 ? bufferSize : android.media.AudioRecord.getMinBufferSize(f[0], f[1], f[2]);
            // 失败时的表现与真 Builder 一致：一律抛 UnsupportedOperationException（SDK 只接这一种）
            AudioRecord record;
            try {
                record = new AudioRecord(source, f[0], f[1], f[2], size);
            } catch (IllegalArgumentException e) {
                throw new UnsupportedOperationException(e.getMessage());
            }
            if (record.getState() == 0) {
                record.release();
                throw new UnsupportedOperationException("Cannot create AudioRecord");
            }
            return record;
        }
    }

    public static int getMinBufferSize(int sampleRateInHz, int channelConfig, int audioFormat) { return 0; }
    public int getState() { return 0; }
    public void release() {}
}

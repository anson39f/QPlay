// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.media;

/** 只是为了能编译下面的 Builder；AudioTrack 本身 API 3 就有，外层这个类不进 dex（见 DROP.txt）。 */
public class AudioTrack {
    public AudioTrack(int streamType, int sampleRateInHz, int channelConfig, int audioFormat, int bufferSizeInBytes, int mode, int sessionId) {}

    /** API 23。API 21/22 上也用这个垫片（那两版有 AudioAttributes 但没有 Builder）。 */
    public static class Builder {
        private AudioAttributes attributes;
        private AudioFormat format;
        private int bufferSize;
        private int mode = 1;      // MODE_STREAM
        private int sessionId;     // 0 = 由系统分配

        public Builder() {}
        public Builder setAudioAttributes(AudioAttributes attributes) { this.attributes = attributes; return this; }
        public Builder setAudioFormat(AudioFormat format) { this.format = format; return this; }
        public Builder setBufferSizeInBytes(int bufferSizeInBytes) { this.bufferSize = bufferSizeInBytes; return this; }
        public Builder setTransferMode(int mode) { this.mode = mode; return this; }
        public Builder setSessionId(int sessionId) { this.sessionId = sessionId; return this; }

        public AudioTrack build() {
            int[] f = format != null ? com.qplay.legacy.QAudioSpec.read(format) : new int[] {44100, 12, 2};
            int size = bufferSize > 0 ? bufferSize : android.media.AudioTrack.getMinBufferSize(f[0], f[1], f[2]);
            // 失败时的表现与真 Builder 一致：一律抛 UnsupportedOperationException
            AudioTrack track;
            try {
                track = new AudioTrack(streamTypeOf(attributes), f[0], f[1], f[2], size, mode, sessionId);
            } catch (IllegalArgumentException e) {
                throw new UnsupportedOperationException(e.getMessage());
            }
            if (track.getState() == 0) {
                track.release();
                throw new UnsupportedOperationException("Cannot create AudioTrack");
            }
            return track;
        }

        /** usage → 流类型，与系统的换算表一致。 */
        static int streamTypeOf(AudioAttributes a) {
            if (a == null) return 3;
            switch (a.getUsage()) {
                case 2: case 3: return 0;                       // 通话 → STREAM_VOICE_CALL
                case 4: return 4;                               // 闹钟
                case 5: case 7: case 8: case 9: case 10: return 5; // 通知
                case 6: return 2;                               // 铃声
                case 13: return 1;                              // 操作提示音 → STREAM_SYSTEM
                default: return 3;                              // 媒体/导航/语音助手 → STREAM_MUSIC
            }
        }
    }

    public static int getMinBufferSize(int sampleRateInHz, int channelConfig, int audioFormat) { return 0; }
    public int getState() { return 0; }
    public void release() {}
}

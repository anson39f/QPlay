// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.media;

/**
 * 只是为了能编译下面的 Builder 和 com.qplay.legacy.QAudioFormat；AudioFormat 本身 API 3 就有，
 * 外层这个类不进 dex（见 DROP.txt）。这里的 getter 对应真系统 API 21 起的同名方法。
 */
public class AudioFormat {
    public AudioFormat() {}
    public int getSampleRate() { return 0; }
    public int getChannelMask() { return 0; }
    public int getEncoding() { return 0; }

    /** API 21。老系统的 AudioFormat 不带参数，所以造出来的是它的子类 QAudioFormat。 */
    public static class Builder {
        private int encoding = 2;      // ENCODING_PCM_16BIT
        private int sampleRate = 44100;
        private int channelMask = 12;  // CHANNEL_OUT_STEREO

        public Builder() {}
        public Builder setEncoding(int encoding) { this.encoding = encoding; return this; }
        public Builder setSampleRate(int sampleRate) { this.sampleRate = sampleRate; return this; }
        public Builder setChannelMask(int channelMask) { this.channelMask = channelMask; return this; }
        public AudioFormat build() { return new com.qplay.legacy.QAudioFormat(sampleRate, channelMask, encoding); }
    }
}

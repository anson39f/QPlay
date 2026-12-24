// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.media;

/** API 21。老系统上只是个数据对象；建 AudioTrack 时由 AudioTrack$Builder 垫片换算成流类型。 */
public final class AudioAttributes {
    private final int usage;
    private final int contentType;
    private final int flags;

    AudioAttributes(int usage, int contentType, int flags) {
        this.usage = usage;
        this.contentType = contentType;
        this.flags = flags;
    }

    public int getUsage() { return usage; }
    public int getContentType() { return contentType; }
    public int getFlags() { return flags; }

    @Override
    public boolean equals(Object o) {
        if (!(o instanceof AudioAttributes)) return false;
        AudioAttributes a = (AudioAttributes) o;
        return usage == a.usage && contentType == a.contentType && flags == a.flags;
    }

    @Override public int hashCode() { return (usage * 31 + contentType) * 31 + flags; }
    @Override public String toString() { return "AudioAttributes: usage=" + usage + " content=" + contentType + " flags=0x" + Integer.toHexString(flags); }

    public static class Builder {
        private int usage;
        private int contentType;
        private int flags;

        public Builder() {}

        public Builder(AudioAttributes aa) {
            usage = aa.usage;
            contentType = aa.contentType;
            flags = aa.flags;
        }

        public Builder setUsage(int usage) { this.usage = usage; return this; }
        public Builder setContentType(int contentType) { this.contentType = contentType; return this; }
        public Builder setFlags(int flags) { this.flags |= flags; return this; }

        /** 流类型 → usage，与系统的换算表一致。 */
        public Builder setLegacyStreamType(int streamType) {
            switch (streamType) {
                case 0: usage = 2; contentType = 1; break;   // VOICE_CALL → VOICE_COMMUNICATION / SPEECH
                case 1: usage = 13; contentType = 4; break;  // SYSTEM → ASSISTANCE_SONIFICATION / SONIFICATION
                case 2: usage = 6; contentType = 4; break;   // RING → NOTIFICATION_RINGTONE
                case 4: usage = 4; contentType = 4; break;   // ALARM
                case 5: usage = 5; contentType = 4; break;   // NOTIFICATION
                default: usage = 1; contentType = 2; break;  // MUSIC → MEDIA / MUSIC
            }
            return this;
        }

        public AudioAttributes build() { return new AudioAttributes(usage, contentType, flags); }
    }
}

package com.qplay.legacy;

import android.media.AudioFormat;

/**
 * 老系统（API < 21）上 AudioFormat$Builder 垫片造出来的对象：带着采样率/声道/编码的 AudioFormat 子类。
 * 只会在老系统上被加载（那里的 AudioFormat 不是 final）；新系统走真的 AudioFormat.Builder，碰不到这个类。
 */
public final class QAudioFormat extends AudioFormat {
    public final int sampleRate;
    public final int channelMask;
    public final int encoding;

    public QAudioFormat(int sampleRate, int channelMask, int encoding) {
        this.sampleRate = sampleRate;
        this.channelMask = channelMask;
        this.encoding = encoding;
    }
}

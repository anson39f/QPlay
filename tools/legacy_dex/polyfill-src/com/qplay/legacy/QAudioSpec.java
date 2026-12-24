package com.qplay.legacy;

import android.media.AudioFormat;
import android.os.Build;

/** AudioTrack$Builder / AudioRecord$Builder 垫片共用：从 AudioFormat 里取参数。 */
public final class QAudioSpec {
    private QAudioSpec() {}

    /**
     * 返回 {采样率, 声道掩码, 编码}。API 21/22 上 AudioFormat 是系统真 Builder 造的，用真 getter；
     * 更老的系统上是垫片造的 QAudioFormat，读它的字段。分支按系统版本走，新系统上不会去加载 QAudioFormat。
     */
    public static int[] read(AudioFormat f) {
        if (Build.VERSION.SDK_INT >= 21) return new int[] {f.getSampleRate(), f.getChannelMask(), f.getEncoding()};
        QAudioFormat q = (QAudioFormat) f;
        return new int[] {q.sampleRate, q.channelMask, q.encoding};
    }
}

// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package javax.crypto.spec;

/**
 * API 19。4.1 自带的加密库（BC）做 AES-GCM 解密时只认 IvParameterSpec、认证标签固定 128 位，
 * 所以这里直接继承 IvParameterSpec：SDK 照常 new GCMParameterSpec(128, iv, off, len) 传给 Cipher.init 即可。
 * 已在安卓 4.1.2 模拟器上用 NIST GCM 标准向量验证过。
 */
public class GCMParameterSpec extends IvParameterSpec {
    private final int tLen;

    public GCMParameterSpec(int tLen, byte[] src) {
        this(tLen, src, 0, src.length);
    }

    public GCMParameterSpec(int tLen, byte[] src, int offset, int len) {
        super(src, offset, len);
        if (tLen != 128) throw new IllegalArgumentException("老系统上只支持 128 位认证标签，收到 " + tLen);
        this.tLen = tLen;
    }

    public int getTLen() {
        return tLen;
    }
}

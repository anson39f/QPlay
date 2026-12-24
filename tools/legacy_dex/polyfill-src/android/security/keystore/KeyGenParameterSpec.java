// 老安卓垫片：系统没有这个类时（见类注释里的 API 级别）顶替它，让继承/引用它的类能加载。
// 系统自带这个类时，启动类路径优先，本文件不生效。只需要类名、继承关系和被调用到的成员。
package android.security.keystore;

import java.security.spec.AlgorithmParameterSpec;

/** API 23。只承载别名等参数，真正生成密钥的是 com.qplay.legacy.QLegacyKeys 里的软件实现。 */
public final class KeyGenParameterSpec implements AlgorithmParameterSpec {
    private final String alias;
    private final int purposes;
    private final AlgorithmParameterSpec spec;

    KeyGenParameterSpec(String alias, int purposes, AlgorithmParameterSpec spec) {
        this.alias = alias;
        this.purposes = purposes;
        this.spec = spec;
    }

    public String getKeystoreAlias() { return alias; }
    public int getPurposes() { return purposes; }
    public AlgorithmParameterSpec getAlgorithmParameterSpec() { return spec; }

    public static final class Builder {
        private final String alias;
        private final int purposes;
        private AlgorithmParameterSpec spec;

        public Builder(String keystoreAlias, int purposes) {
            if (keystoreAlias == null) throw new NullPointerException("keystoreAlias == null");
            this.alias = keystoreAlias;
            this.purposes = purposes;
        }

        public Builder setAlgorithmParameterSpec(AlgorithmParameterSpec spec) { this.spec = spec; return this; }
        public Builder setDigests(String... digests) { return this; }
        public Builder setKeySize(int keySize) { return this; }
        public Builder setUserAuthenticationRequired(boolean required) { return this; }
        public KeyGenParameterSpec build() { return new KeyGenParameterSpec(alias, purposes, spec); }
    }
}

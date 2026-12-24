package com.qplay.legacy;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.security.AlgorithmParameters;
import java.security.AlgorithmParametersSpi;
import java.security.InvalidAlgorithmParameterException;
import java.security.Key;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.KeyStoreSpi;
import java.security.NoSuchAlgorithmException;
import java.security.NoSuchProviderException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.ECParameterSpec;
import java.security.spec.InvalidParameterSpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.Enumeration;
import java.util.List;

/**
 * SDK 认证（KeyNegotiator）在老系统上的密钥支撑。rules.txt 用 X 规则把 KeyNegotiator 里的三个
 * getInstance 调用换到这里；系统本身支持时原样转调，不支持才用下面的软件实现：
 *
 *   - AndroidKeyStore 里的 EC 密钥（API 23 起）→ 应用私有目录里的文件密钥库。
 *     文件：files/qplay_legacy_keys/&lt;别名的十六进制&gt;.key = [int 长度][PKCS#8 私钥][int 长度][X.509 公钥]。
 *     注意：这比系统密钥库弱——私钥明文存在应用私有目录，能读到该目录的人（root）就能拿走。
 *     老系统没有可用的硬件密钥库，这是唯一能让配对认证跑起来的办法。
 *   - AlgorithmParameters "EC"（4.1 自带的加密库没有）→ 用同名曲线现生成一对密钥，取它的曲线参数。
 *
 * 已在安卓 4.1.2 模拟器上实测：EC 密钥生成 / ECDSA / ECDH / KeyFactory 系统自带（BC）都可用。
 */
public final class QLegacyKeys {
    private QLegacyKeys() {}

    static final String ANDROID_KEY_STORE = "AndroidKeyStore";
    private static volatile File sDir;

    /** 测试用：指定密钥目录（正常运行时取应用的 files 目录）。 */
    public static void setDirForTest(File dir) {
        sDir = dir;
    }

    static boolean softKeys() {
        return Build.VERSION.SDK_INT < 23;
    }

    static File dir() throws IOException {
        File d = sDir;
        if (d == null) {
            try {
                Object app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                File files = (File) app.getClass().getMethod("getFilesDir").invoke(app);
                d = new File(files, "qplay_legacy_keys");
            } catch (Throwable t) {
                throw new IOException("拿不到应用私有目录: " + t);
            }
            sDir = d;
        }
        if (!d.isDirectory() && !d.mkdirs() && !d.isDirectory()) throw new IOException("建不了目录 " + d);
        return d;
    }

    static File fileOf(String alias) throws IOException {
        StringBuilder sb = new StringBuilder();
        for (byte b : alias.getBytes("UTF-8")) sb.append(String.format("%02x", b & 0xff));
        return new File(dir(), sb + ".key");
    }

    static void save(String alias, KeyPair kp) throws IOException {
        File f = fileOf(alias);
        File tmp = new File(f.getPath() + ".tmp");
        DataOutputStream out = new DataOutputStream(new FileOutputStream(tmp));
        try {
            byte[] priv = kp.getPrivate().getEncoded();
            byte[] pub = kp.getPublic().getEncoded();
            out.writeInt(priv.length);
            out.write(priv);
            out.writeInt(pub.length);
            out.write(pub);
            out.flush();
        } finally {
            out.close();
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) throw new IOException("写不了 " + f);
        }
    }

    static KeyPair load(String alias) {
        try {
            File f = fileOf(alias);
            if (!f.isFile()) return null;
            DataInputStream in = new DataInputStream(new FileInputStream(f));
            try {
                byte[] priv = new byte[in.readInt()];
                in.readFully(priv);
                byte[] pub = new byte[in.readInt()];
                in.readFully(pub);
                KeyFactory kf = KeyFactory.getInstance("EC");
                return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(pub)),
                        kf.generatePrivate(new PKCS8EncodedKeySpec(priv)));
            } finally {
                in.close();
            }
        } catch (Exception e) {
            return null;
        }
    }

    // ---------- 改写目标 ----------

    public static KeyStore keyStoreGetInstance(String type) throws KeyStoreException {
        if (softKeys() && ANDROID_KEY_STORE.equals(type)) return new SoftKeyStore();
        return KeyStore.getInstance(type);
    }

    public static KeyPairGenerator keyPairGeneratorGetInstance(String algorithm, String provider)
            throws NoSuchAlgorithmException, NoSuchProviderException {
        if (softKeys() && ANDROID_KEY_STORE.equals(provider)) return new SoftKeyPairGenerator(algorithm);
        return KeyPairGenerator.getInstance(algorithm, provider);
    }

    public static AlgorithmParameters algorithmParametersGetInstance(String algorithm) throws NoSuchAlgorithmException {
        try {
            return AlgorithmParameters.getInstance(algorithm);
        } catch (NoSuchAlgorithmException e) {
            if (!"EC".equals(algorithm)) throw e;
            return new EcParameters();
        }
    }

    // ---------- 文件密钥库 ----------

    static final class SoftKeyStore extends KeyStore {
        SoftKeyStore() {
            super(new SoftKeyStoreSpi(), null, ANDROID_KEY_STORE);
        }
    }

    /** 只为把公钥带出去：KeyStore.PrivateKeyEntry 要求有证书链，SDK 只调 getCertificate().getPublicKey()。 */
    static final class PublicKeyHolder extends Certificate {
        private final PublicKey key;

        PublicKeyHolder(PublicKey key) {
            super("QPlaySoft");
            this.key = key;
        }

        @Override public byte[] getEncoded() { return key.getEncoded(); }
        @Override public void verify(PublicKey k) {}
        @Override public void verify(PublicKey k, String sigProvider) {}
        @Override public String toString() { return "QPlaySoft public key holder"; }
        @Override public PublicKey getPublicKey() { return key; }
    }

    static final class SoftKeyStoreSpi extends KeyStoreSpi {
        @Override
        public Key engineGetKey(String alias, char[] password) {
            KeyPair kp = load(alias);
            return kp == null ? null : kp.getPrivate();
        }

        @Override
        public Certificate[] engineGetCertificateChain(String alias) {
            KeyPair kp = load(alias);
            return kp == null ? null : new Certificate[] {new PublicKeyHolder(kp.getPublic())};
        }

        @Override
        public Certificate engineGetCertificate(String alias) {
            KeyPair kp = load(alias);
            return kp == null ? null : new PublicKeyHolder(kp.getPublic());
        }

        @Override
        public KeyStore.Entry engineGetEntry(String alias, KeyStore.ProtectionParameter protParam) {
            KeyPair kp = load(alias);
            if (kp == null) return null;
            return new KeyStore.PrivateKeyEntry(kp.getPrivate(), new Certificate[] {new PublicKeyHolder(kp.getPublic())});
        }

        @Override
        public Date engineGetCreationDate(String alias) {
            try {
                File f = fileOf(alias);
                return f.isFile() ? new Date(f.lastModified()) : null;
            } catch (IOException e) {
                return null;
            }
        }

        @Override
        public void engineSetKeyEntry(String alias, Key key, char[] password, Certificate[] chain) throws KeyStoreException {
            throw new KeyStoreException("不支持导入密钥");
        }

        @Override
        public void engineSetKeyEntry(String alias, byte[] key, Certificate[] chain) throws KeyStoreException {
            throw new KeyStoreException("不支持导入密钥");
        }

        @Override
        public void engineSetCertificateEntry(String alias, Certificate cert) throws KeyStoreException {
            throw new KeyStoreException("不支持证书条目");
        }

        @Override
        public void engineDeleteEntry(String alias) throws KeyStoreException {
            try {
                File f = fileOf(alias);
                if (f.exists() && !f.delete()) throw new KeyStoreException("删不掉 " + f);
            } catch (IOException e) {
                throw new KeyStoreException(e.toString());
            }
        }

        @Override
        public Enumeration<String> engineAliases() {
            List<String> out = new ArrayList<String>();
            try {
                String[] names = dir().list();
                if (names != null) {
                    for (String n : names) {
                        if (!n.endsWith(".key")) continue;
                        String hex = n.substring(0, n.length() - 4);
                        byte[] b = new byte[hex.length() / 2];
                        for (int i = 0; i < b.length; i++) b[i] = (byte) Integer.parseInt(hex.substring(2 * i, 2 * i + 2), 16);
                        out.add(new String(b, "UTF-8"));
                    }
                }
            } catch (Exception ignored) {
                // 目录不可用就当作空库
            }
            return Collections.enumeration(out);
        }

        @Override
        public boolean engineContainsAlias(String alias) {
            try {
                return fileOf(alias).isFile();
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public int engineSize() {
            return Collections.list(engineAliases()).size();
        }

        @Override public boolean engineIsKeyEntry(String alias) { return engineContainsAlias(alias); }
        @Override public boolean engineIsCertificateEntry(String alias) { return false; }
        @Override public String engineGetCertificateAlias(Certificate cert) { return null; }
        @Override public void engineStore(OutputStream stream, char[] password) {}
        @Override public void engineLoad(InputStream stream, char[] password) {}
        @Override public void engineLoad(KeyStore.LoadStoreParameter param) {}
    }

    // ---------- 代替 KeyPairGenerator.getInstance("EC", "AndroidKeyStore") ----------

    static final class SoftKeyPairGenerator extends KeyPairGenerator {
        private String alias;

        SoftKeyPairGenerator(String algorithm) {
            super(algorithm);
        }

        @Override
        public void initialize(AlgorithmParameterSpec params) throws InvalidAlgorithmParameterException {
            initialize(params, null);
        }

        @Override
        public void initialize(AlgorithmParameterSpec params, SecureRandom random) throws InvalidAlgorithmParameterException {
            if (!(params instanceof KeyGenParameterSpec)) {
                throw new InvalidAlgorithmParameterException("需要 KeyGenParameterSpec，拿到的是 " + params);
            }
            alias = ((KeyGenParameterSpec) params).getKeystoreAlias();
        }

        @Override
        public KeyPair generateKeyPair() {
            if (alias == null) throw new IllegalStateException("还没 initialize");
            try {
                KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                g.initialize(new ECGenParameterSpec("secp256r1"));
                KeyPair kp = g.generateKeyPair();
                save(alias, kp);
                return kp;
            } catch (Exception e) {
                throw new IllegalStateException("生成认证密钥失败: " + e, e);
            }
        }
    }

    // ---------- 代替 AlgorithmParameters.getInstance("EC") ----------

    static final class EcParameters extends AlgorithmParameters {
        EcParameters() {
            super(new EcParametersSpi(), null, "EC");
        }
    }

    static final class EcParametersSpi extends AlgorithmParametersSpi {
        private ECParameterSpec spec;

        @Override
        protected void engineInit(AlgorithmParameterSpec paramSpec) throws InvalidParameterSpecException {
            if (paramSpec instanceof ECParameterSpec) {
                spec = (ECParameterSpec) paramSpec;
            } else if (paramSpec instanceof ECGenParameterSpec) {
                try {
                    KeyPairGenerator g = KeyPairGenerator.getInstance("EC");
                    g.initialize(paramSpec);
                    spec = ((ECPublicKey) g.generateKeyPair().getPublic()).getParams();
                } catch (Exception e) {
                    throw new InvalidParameterSpecException("不支持的曲线: " + e);
                }
            } else {
                throw new InvalidParameterSpecException("不支持的参数类型: " + paramSpec);
            }
        }

        @Override
        protected void engineInit(byte[] params) throws IOException {
            throw new IOException("不支持从编码初始化");
        }

        @Override
        protected void engineInit(byte[] params, String format) throws IOException {
            throw new IOException("不支持从编码初始化");
        }

        @Override
        @SuppressWarnings("unchecked")
        protected <T extends AlgorithmParameterSpec> T engineGetParameterSpec(Class<T> paramSpec) throws InvalidParameterSpecException {
            if (spec != null && paramSpec != null && paramSpec.isAssignableFrom(ECParameterSpec.class)) return (T) spec;
            throw new InvalidParameterSpecException("只支持 ECParameterSpec");
        }

        @Override
        protected byte[] engineGetEncoded() throws IOException {
            throw new IOException("不支持编码");
        }

        @Override
        protected byte[] engineGetEncoded(String format) throws IOException {
            throw new IOException("不支持编码");
        }

        @Override
        protected String engineToString() {
            return "EC parameters";
        }
    }
}

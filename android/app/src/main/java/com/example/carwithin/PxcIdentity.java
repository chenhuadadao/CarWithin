package com.example.carwithin;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.interfaces.RSAKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Cipher;

/**
 * Local RSA-1024 or RSA-2048 identity for EasyConn / CarbitLink PXC HUID authentication.
 *
 * <p>Implements raw PKCS#1 v1.5 type-1 signing ({@code RSA/ECB/PKCS1Padding} with the private key),
 * matching iOS {@code TailingIdentity.sign} ({@code .rsaSignatureDigestPKCS1v15Raw}) and
 * {@code TailingConnection.java} without digest wrapping. Uses {@link java.util.Base64} (API 26+)
 * so all signing/verification logic runs unmodified in JVM unit tests and Android runtime.
 */
public final class PxcIdentity {
    private static final Object STORE_LOCK = new Object();

    private final String phoneId;
    private final KeyPair keyPair;
    private final int keyBits;

    public PxcIdentity(String phoneId, KeyPair keyPair) {
        this.phoneId = Objects.requireNonNull(phoneId, "phoneId");
        this.keyPair = Objects.requireNonNull(keyPair, "keyPair");
        if (phoneId.trim().isEmpty()) {
            throw new IllegalArgumentException("phoneId 不能为空");
        }
        if (!(keyPair.getPublic() instanceof RSAKey rsaPub) || !(keyPair.getPrivate() instanceof RSAKey)) {
            throw new IllegalArgumentException("PXC 身份必须为 RSA 密钥对");
        }
        int bits = rsaPub.getModulus().bitLength();
        if (bits != 1024 && bits != 2048) {
            throw new IllegalArgumentException("PXC RSA 密钥位数仅支持 1024 或 2048，当前：" + bits);
        }
        this.keyBits = bits;
    }

    public static PxcIdentity generate(int keyBits) throws IOException {
        if (keyBits != 1024 && keyBits != 2048) {
            throw new IllegalArgumentException("RSA 密钥位数仅支持 1024 或 2048，收到：" + keyBits);
        }
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(keyBits);
            return new PxcIdentity(UUID.randomUUID().toString(), generator.generateKeyPair());
        } catch (GeneralSecurityException e) {
            throw new IOException("生成 RSA-" + keyBits + " 身份失败", e);
        }
    }

    public static PxcIdentity fromEncoded(String phoneId, byte[] publicKeyDer, byte[] privateKeyPkcs8, int expectedKeyBits)
            throws IOException {
        try {
            KeyFactory factory = KeyFactory.getInstance("RSA");
            PublicKey pub = factory.generatePublic(new X509EncodedKeySpec(publicKeyDer));
            PrivateKey priv = factory.generatePrivate(new PKCS8EncodedKeySpec(privateKeyPkcs8));
            PxcIdentity identity = new PxcIdentity(phoneId, new KeyPair(pub, priv));
            if (identity.keyBits != expectedKeyBits) {
                throw new IOException("RSA 密钥长度不符：期望 " + expectedKeyBits + "，实际 " + identity.keyBits);
            }
            return identity;
        } catch (GeneralSecurityException e) {
            throw new IOException("解析已保存的 RSA 身份失败", e);
        }
    }

    /**
     * Loads or creates a persistent RSA identity in Android {@link SharedPreferences}, isolated by
     * key size ({@code pxc_identity_rsa1024} / {@code pxc_identity_rsa2048}) so existing
     * {@code tailing_identity} storage is never modified.
     */
    public static PxcIdentity loadOrCreateAndroid(Context context, int keyBits) throws IOException {
        Objects.requireNonNull(context, "context");
        if (keyBits != 1024 && keyBits != 2048) {
            throw new IllegalArgumentException("RSA 密钥位数仅支持 1024 或 2048，收到：" + keyBits);
        }
        synchronized (STORE_LOCK) {
            SharedPreferences prefs = context.getApplicationContext()
                    .getSharedPreferences("pxc_identity_rsa" + keyBits, Context.MODE_PRIVATE);
            String phoneId = prefs.getString("phone_id", null);
            String pubB64 = prefs.getString("public", null);
            String privB64 = prefs.getString("private", null);
            if (phoneId != null && pubB64 != null && privB64 != null) {
                return fromEncoded(
                        phoneId,
                        Base64.getDecoder().decode(pubB64),
                        Base64.getDecoder().decode(privB64),
                        keyBits);
            }
            PxcIdentity created = generate(keyBits);
            boolean saved = prefs.edit()
                    .putString("phone_id", created.phoneId())
                    .putString("public", created.publicKeyBase64())
                    .putString("private", Base64.getEncoder().encodeToString(created.keyPair.getPrivate().getEncoded()))
                    .commit();
            if (!saved) {
                throw new IOException("无法持久化 PXC RSA-" + keyBits + " 身份");
            }
            return created;
        }
    }

    public String phoneId() {
        return phoneId;
    }

    public int keyBits() {
        return keyBits;
    }

    public int blockSizeBytes() {
        return keyBits / 8;
    }

    /** X.509 SubjectPublicKeyInfo DER bytes (matches wire {@code pubkey} format). */
    public byte[] publicKeyDer() {
        return keyPair.getPublic().getEncoded();
    }

    public String publicKeyBase64() {
        return Base64.getEncoder().encodeToString(publicKeyDer());
    }

    public PublicKey publicKey() {
        return keyPair.getPublic();
    }

    /** SHA-256 first 8 bytes lowercase hex fingerprint, matching iOS {@code NS150LAIdentity.fingerprint}. */
    public String publicKeyFingerprintHex() throws IOException {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(publicKeyDer());
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                sb.append(String.format("%02x", digest[i] & 0xFF));
            }
            return sb.toString();
        } catch (GeneralSecurityException e) {
            throw new IOException("计算公钥指纹失败", e);
        }
    }

    /**
     * Signs raw UTF-8 {@code huid} bytes with PKCS#1 v1.5 type-1 padding (no digest wrapping),
     * matching iOS {@code SecKeyCreateSignature(.rsaSignatureDigestPKCS1v15Raw)}.
     */
    public byte[] signHuid(String huid) throws IOException {
        if (huid == null || huid.isEmpty()) {
            throw new IOException("仪表 HUID 不能为空");
        }
        byte[] raw = huid.getBytes(StandardCharsets.UTF_8);
        int maxLen = blockSizeBytes() - 11;
        if (raw.length > maxLen) {
            throw new IOException("仪表 HUID 长度超出 RSA-" + keyBits + " 签名上限：" + raw.length + " > " + maxLen);
        }
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.ENCRYPT_MODE, keyPair.getPrivate());
            return cipher.doFinal(raw);
        } catch (GeneralSecurityException e) {
            throw new IOException("RSA-" + keyBits + " 签名 HUID 失败", e);
        }
    }

    /** Verifies a raw PKCS#1 v1.5 type-1 signature against {@code huid}. */
    public boolean verifyHuid(byte[] signature, String huid) {
        if (signature == null || huid == null || signature.length != blockSizeBytes()) {
            return false;
        }
        try {
            Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
            cipher.init(Cipher.DECRYPT_MODE, keyPair.getPublic());
            byte[] recovered = cipher.doFinal(signature);
            return Arrays.equals(recovered, huid.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            return false;
        }
    }
}

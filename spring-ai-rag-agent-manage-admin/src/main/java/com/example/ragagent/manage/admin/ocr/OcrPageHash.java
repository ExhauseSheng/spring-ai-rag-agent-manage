package com.example.ragagent.manage.admin.ocr;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/** 页 PNG 的内容指纹（SHA-256 小写 hex）：续跑时同指纹即复用，不再调侧车。 */
public final class OcrPageHash {

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private OcrPageHash() {
    }

    public static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(bytes);
            char[] out = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int v = digest[i] & 0xff;
                out[i * 2] = HEX[v >>> 4];
                out[i * 2 + 1] = HEX[v & 0x0f];
            }
            return new String(out);
        } catch (NoSuchAlgorithmException e) {
            // JVM 必有 SHA-256；缺失属于环境损坏，不能静默当“无缓存”
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
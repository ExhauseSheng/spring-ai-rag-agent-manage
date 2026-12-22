package com.example.ragagent.manage.admin.common;

import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** 原始文件字节 SHA-256（S39 上传去重；只对新上传生效）。 */
public final class ContentHash {

    private ContentHash() {
    }

    public static String sha256(byte[] bytes) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    public static String sha256(InputStream in) {
        try {
            return sha256(in.readAllBytes());
        } catch (java.io.IOException e) {
            throw new IllegalStateException("读取文件失败", e);
        }
    }
}
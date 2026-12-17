package com.example.ragagent.manage.admin.storage;

import java.util.Collection;

/**
 * SEC-04：MinIO 凭证启动校验。
 *
 * <p>type=minio 时：local/e2e/test profile 允许显式配置 {@code minioadmin}（仍不允许为空）；
 * 其它（生产）profile 下凭证为空或等于 {@code minioadmin} 直接启动失败，并指向环境变量。</p>
 */
public final class StorageCredentialValidator {

    private StorageCredentialValidator() {
    }

    public static void validate(StorageProperties props, Collection<String> profiles) {
        if (!"minio".equalsIgnoreCase(props.getType())) {
            return;
        }
        StorageProperties.Minio cfg = props.getMinio();
        String access = cfg.getAccessKey();
        String secret = cfg.getSecretKey();
        boolean blank = isBlank(access) || isBlank(secret);
        boolean weakDefault = "minioadmin".equals(access) || "minioadmin".equals(secret);
        boolean dev = profiles != null && profiles.stream().anyMatch(p -> "local".equalsIgnoreCase(p)
                || "e2e".equalsIgnoreCase(p) || "test".equalsIgnoreCase(p));
        if (blank) {
            throw new IllegalStateException(
                    "MinIO 凭证未配置：请设置环境变量 MINIO_ACCESS_KEY 与 MINIO_SECRET_KEY");
        }
        if (!dev && weakDefault) {
            throw new IllegalStateException(
                    "禁止在生产环境使用默认 MinIO 凭证 minioadmin：请设置环境变量 MINIO_ACCESS_KEY 与 MINIO_SECRET_KEY");
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
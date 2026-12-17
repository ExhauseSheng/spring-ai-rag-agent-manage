package com.example.ragagent.manage.admin.storage;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 文件存储配置（技术报告 §3.3 application.yml app.storage 段）。
 * type=minio → MinioStorageService；type=local → LocalDiskStorageService。
 */
@ConfigurationProperties(prefix = "app.storage")
public class StorageProperties {

    /** 存储介质：minio（默认）| local（MinIO 部署前兜底） */
    private String type = "minio";

    private final Minio minio = new Minio();
    private final Local local = new Local();

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public Minio getMinio() {
        return minio;
    }

    public Local getLocal() {
        return local;
    }

    public static class Minio {
        private String endpoint = "http://localhost:9000";
        // SEC-04：移除字段级默认凭证；必须由配置/环境变量显式提供（local/e2e 在 profile 中显式给 minioadmin）
        private String accessKey;
        private String secretKey;
        private String bucket = "kb-documents";

        public String getEndpoint() {
            return endpoint;
        }

        public void setEndpoint(String endpoint) {
            this.endpoint = endpoint;
        }

        public String getAccessKey() {
            return accessKey;
        }

        public void setAccessKey(String accessKey) {
            this.accessKey = accessKey;
        }

        public String getSecretKey() {
            return secretKey;
        }

        public void setSecretKey(String secretKey) {
            this.secretKey = secretKey;
        }

        public String getBucket() {
            return bucket;
        }

        public void setBucket(String bucket) {
            this.bucket = bucket;
        }
    }

    public static class Local {
        /** 本地磁盘根目录（相对运行目录） */
        private String baseDir = "./data/kb-documents";

        public String getBaseDir() {
            return baseDir;
        }

        public void setBaseDir(String baseDir) {
            this.baseDir = baseDir;
        }
    }
}

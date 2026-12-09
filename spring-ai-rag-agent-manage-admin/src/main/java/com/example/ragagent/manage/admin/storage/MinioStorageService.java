package com.example.ragagent.manage.admin.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

import io.minio.BucketExistsArgs;
import io.minio.GetObjectArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.PutObjectArgs;
import io.minio.RemoveObjectArgs;

/**
 * MinIO 对象存储主实现（app.storage.type=minio，默认，技术报告 §3.3）。
 *
 * <p>bucket 启动时自动创建（不存在则建）。为保证 MinIO 短暂不可达时不阻断应用启动
 * （M2 验收要求"Ollama/中间件停止不崩溃"的同等健壮性），建桶采用
 * 首次写入时惰性确保 + 启动仅告警的策略：启动尝试失败只打 warn，
 * 真正上传时再重试建桶并抛出可读错误。</p>
 */
@Service
@ConditionalOnProperty(name = "app.storage.type", havingValue = "minio", matchIfMissing = true)
public class MinioStorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(MinioStorageService.class);

    private final MinioClient client;
    private final String bucket;
    /** bucket 是否已确认存在，避免每次上传都发一次 bucketExists 请求（性能） */
    private volatile boolean bucketReady;

    public MinioStorageService(StorageProperties props) {
        StorageProperties.Minio cfg = props.getMinio();
        this.bucket = cfg.getBucket();
        this.client = MinioClient.builder()
                .endpoint(cfg.getEndpoint())
                .credentials(cfg.getAccessKey(), cfg.getSecretKey())
                .build();
        // 启动期尽力而为建桶：失败不阻断（上传时会再确保并给出明确错误）
        try {
            ensureBucket();
            log.info("MinioStorageService initialized, endpoint={}, bucket={}", cfg.getEndpoint(), bucket);
        } catch (Exception e) {
            log.warn("MinIO 启动时建桶失败（应用继续启动，上传时将重试）: {}", e.getMessage());
        }
    }

    @Override
    public String store(String kbId, String docId, String filename, InputStream in, long size) throws IOException {
        String objectKey = kbId + "/" + docId + "/" + UUID.randomUUID() + extensionOf(filename);
        try {
            // 上传前确保 bucket（启动期建桶失败时此处重试，给出可读错误）
            ensureBucket();
            // 第三参 partSize 传 -1L 表示单 part 整体上传（有精确 size，无需分片缓冲）
            client.putObject(PutObjectArgs.builder()
                    .bucket(bucket)
                    .object(objectKey)
                    .stream(in, size, -1L)
                    .build());
        } catch (Exception e) {
            throw new IOException("文件存储失败（MinIO）: " + e.getMessage(), e);
        }
        return objectKey;
    }

    @Override
    public InputStream load(String objectKey) throws IOException {
        try {
            return client.getObject(GetObjectArgs.builder().bucket(bucket).object(objectKey).build());
        } catch (Exception e) {
            throw new IOException("文件读取失败（MinIO）: " + e.getMessage(), e);
        }
    }

    @Override
    public void delete(String objectKey) throws IOException {
        try {
            client.removeObject(RemoveObjectArgs.builder().bucket(bucket).object(objectKey).build());
            // MinIO removeObject 对不存在的对象不报错，天然幂等
        } catch (Exception e) {
            // 删除联动不因单个对象失败而阻断级联删除，记录日志供排查
            log.warn("删除存储对象失败 objectKey={}: {}", objectKey, e.getMessage());
        }
    }

    /** 确保 bucket 存在（幂等；并发下重复 makeBucket 会被 MinIO 忽略或抛可容忍异常）。 */
    private void ensureBucket() throws Exception {
        if (bucketReady) {
            return;
        }
        synchronized (this) {
            if (bucketReady) {
                return;
            }
            if (!client.bucketExists(BucketExistsArgs.builder().bucket(bucket).build())) {
                client.makeBucket(MakeBucketArgs.builder().bucket(bucket).build());
            }
            bucketReady = true;
        }
    }

    private static String extensionOf(String filename) {
        int dot = filename == null ? -1 : filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot) : "";
    }
}

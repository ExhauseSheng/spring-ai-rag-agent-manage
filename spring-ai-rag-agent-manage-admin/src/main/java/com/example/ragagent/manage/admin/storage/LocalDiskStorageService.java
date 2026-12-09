package com.example.ragagent.manage.admin.storage;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/**
 * 本地磁盘存储（app.storage.type=local，MinIO 部署前兜底，技术报告 §3.3）。
 *
 * <p>对象 key 形如 {kbId}/{docId}/{uuid}{ext}，落盘为 {baseDir}/{key}。
 * 删除幂等：文件不存在不报错。</p>
 */
@Service
@ConditionalOnProperty(name = "app.storage.type", havingValue = "local")
public class LocalDiskStorageService implements StorageService {

    private static final Logger log = LoggerFactory.getLogger(LocalDiskStorageService.class);

    private final Path baseDir;

    public LocalDiskStorageService(StorageProperties props) {
        this.baseDir = Paths.get(props.getLocal().getBaseDir()).toAbsolutePath().normalize();
        try {
            Files.createDirectories(baseDir);
            log.info("LocalDiskStorageService initialized, baseDir={}", baseDir);
        } catch (IOException e) {
            // 启动期目录创建失败即快速失败，避免上传时才暴露配置问题
            throw new IllegalStateException("无法创建本地存储目录: " + baseDir, e);
        }
    }

    @Override
    public String store(String kbId, String docId, String filename, InputStream in, long size) throws IOException {
        String ext = extensionOf(filename);
        // key 内文件名用 uuid，避免原始文件名特殊字符/覆盖问题（原始名存 document.filename）
        String objectKey = kbId + "/" + docId + "/" + UUID.randomUUID() + ext;
        Path target = resolve(objectKey);
        Files.createDirectories(target.getParent());
        // 先写临时文件再原子移动，避免解析任务读到写了一半的文件
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        try (OutputStream out = Files.newOutputStream(tmp)) {
            in.transferTo(out);
        }
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        return objectKey;
    }

    @Override
    public InputStream load(String objectKey) throws IOException {
        return Files.newInputStream(resolve(objectKey));
    }

    @Override
    public void delete(String objectKey) throws IOException {
        Files.deleteIfExists(resolve(objectKey));
    }

    /** 防目录穿越：key 解析后必须仍在 baseDir 之下。 */
    private Path resolve(String objectKey) throws IOException {
        Path p = baseDir.resolve(objectKey).normalize();
        if (!p.startsWith(baseDir)) {
            throw new IOException("非法对象 key: " + objectKey);
        }
        return p;
    }

    private static String extensionOf(String filename) {
        int dot = filename == null ? -1 : filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot) : "";
    }
}

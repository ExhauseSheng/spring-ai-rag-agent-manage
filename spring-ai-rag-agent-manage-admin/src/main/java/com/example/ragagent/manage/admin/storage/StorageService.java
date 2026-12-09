package com.example.ragagent.manage.admin.storage;

import java.io.IOException;
import java.io.InputStream;

/**
 * 文档对象存储抽象（技术报告 §3.3）。
 *
 * <p>设计原则：接口抽象 + MinIO 主实现（app.storage.type=minio，默认）
 * + 本地磁盘兜底（app.storage.type=local，MinIO 部署前开发用）。
 * 业务代码只依赖本接口，切换存储介质仅改配置，代码零改动。</p>
 *
 * <p>对象 key 规则：{kbId}/{docId}/{uuid}{扩展名}；
 * 原始文件名/大小存 MySQL document 表（stored_path 列存 objectKey）。</p>
 */
public interface StorageService {

    /**
     * 存储上传的原始文件。
     *
     * @param kbId     知识库 id（字符串拼入 key，便于按库清理）
     * @param docId    文档 id（上传前已生成，雪花 id）
     * @param filename 原始文件名（仅用于取扩展名，key 中用 uuid 保证唯一）
     * @param in       文件输入流（由调用方关闭或本实现负责关闭？→ 本实现不关闭，调用方负责）
     * @param size     文件字节数（MinIO putObject 需要；本地实现可忽略）
     * @return objectKey（持久化到 document.stored_path）
     * @throws IOException 存储介质不可写
     */
    String store(String kbId, String docId, String filename, InputStream in, long size) throws IOException;

    /**
     * 按 objectKey 打开读取流（下载原文件、重新解析读原文均走此方法）。
     *
     * @throws IOException key 不存在或介质不可读（调用方转 404/500）
     */
    InputStream load(String objectKey) throws IOException;

    /**
     * 删除对象；key 不存在视为成功（幂等，删除联动不因重复删失败）。
     */
    void delete(String objectKey) throws IOException;
}

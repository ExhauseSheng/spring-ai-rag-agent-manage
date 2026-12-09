package com.example.ragagent.manage.admin.chunk;

/**
 * 策略切分产物：正文 + 在 fullText 中的起始偏移（用于回填 sourceRef）。
 *
 * @param content     分段正文（非空，已 trim 掉纯空白段）
 * @param startOffset 分段首字符在 ParsedDocument.fullText 中的偏移
 */
public record SplitChunk(String content, int startOffset) {
}

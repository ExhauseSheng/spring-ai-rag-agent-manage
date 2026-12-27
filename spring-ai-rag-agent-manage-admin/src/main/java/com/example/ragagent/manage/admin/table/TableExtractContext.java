package com.example.ragagent.manage.admin.table;

/**
 * 单次提取上下文（不含限值——限值统一从 {@link TableProperties} 注入，避免两处真相）。
 *
 * @param kbId     知识库 ID（落 document_table.kb_id）
 * @param docId    文档 ID
 * @param ext      小写扩展名
 * @param filename 原始文件名（**只用于类型判断，不落日志**）
 * @param timezone 时区（日期/时间换算用，默认 Asia/Shanghai）
 * @param deadlineMs 绝对截止时间（epoch 毫秒）；提取器在循环里自检，超时即中止
 */
public record TableExtractContext(Long kbId, Long docId, String ext, String filename,
                                  String timezone, long deadlineMs) {

    /** 已超时（提取器在逐行/逐表循环里调用）。 */
    public boolean expired() {
        return System.currentTimeMillis() >= deadlineMs;
    }
}
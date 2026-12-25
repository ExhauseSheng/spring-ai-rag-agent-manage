package com.example.ragagent.manage.admin.knowledge.dto;

/**
 * 问答配置出参（功能设计 4.5 五项 + S45 检索策略）。
 *
 * @param systemPrompt            系统提示词（无配置行时返回内置默认模板——前端预填）
 * @param topN                    召回条数 1~20
 * @param threshold               相似度阈值 0~1（两位小数）
 * @param citationEnabled         引用溯源开关（管理员可关）
 * @param refusalEnabled          拒答开关（P0 强制开，恒 true，前端置灰）
 * @param defaultSystemPrompt     默认提示词模板（"恢复默认"按钮数据源，前端不硬编码防漂移）
 * @param retrievalMode           知识库显式检索方式（null=未单独设置，跟随全局）
 * @param rerankEnabled           知识库显式精排开关（null=跟随全局）
 * @param preset                  预设：inherit（未单独设置）/ doc / table / custom
 * @param effectiveRetrievalMode  实际生效的检索方式（KB 覆盖或全局）
 * @param effectiveRerankEnabled  实际生效的精排开关
 * @param queryRewriteEnabled     KB 显式 Query 改写开关（null=跟随全局；B1/V15）
 * @param effectiveQueryRewriteEnabled 实际生效的 Query 改写开关（KB 三态 > 全局）
 * @param chunkCount              该库当前片段数（库体检）
 * @param hybridMinChunks         混合检索最小片段数（低于此值不允许选 hybrid）
 * @param hybridWarnChunks        黄色警告阈值
 * @param retrievalWarning        非阻断提示（片段偏少）；null=无
 */
public record QaConfigView(String systemPrompt, int topN, double threshold,
                           boolean citationEnabled, boolean refusalEnabled,
                           String defaultSystemPrompt,
                           String retrievalMode, Boolean rerankEnabled, String preset,
                           String effectiveRetrievalMode, boolean effectiveRerankEnabled,
                           Boolean queryRewriteEnabled, boolean effectiveQueryRewriteEnabled,
                           int chunkCount, int hybridMinChunks, int hybridWarnChunks,
                           String retrievalWarning) {
}

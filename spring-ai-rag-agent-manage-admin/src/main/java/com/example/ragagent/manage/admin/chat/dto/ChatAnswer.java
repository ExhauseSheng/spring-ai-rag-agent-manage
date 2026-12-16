package com.example.ragagent.manage.admin.chat.dto;

import java.util.List;

/**
 * 问答响应（接口契约 #15；功能设计 4.6）。
 *
 * @param answer    答案文本（拒答时为固定话术）
 * @param citations 引用列表（引用开关关 → 空；每条含文档/分段定位与原文，供"查看原文"抽屉）
 * @param refusal   拒答标记（true = 无依据拒答，未调用模型）
 * @param sessionId 会话标识（前端续接用）
 */
public record ChatAnswer(String answer, List<Citation> citations, boolean refusal, String sessionId) {

    /**
     * 单条引用（答案中 [n] 序号 → 分段定位）。
     *
     * @param rank     引用编号 n（与答案中 [n] 对应；本次召回排名）
     * @param docId    文档 id
     * @param filename 文档名
     * @param chunkId  分段 id
     * @param chunkSeq 分段序号
     * @param content  分段原文（引用抽屉展示）
     */
    public record Citation(int rank, Long docId, String filename,
                           Long chunkId, int chunkSeq, String content) {
    }
}
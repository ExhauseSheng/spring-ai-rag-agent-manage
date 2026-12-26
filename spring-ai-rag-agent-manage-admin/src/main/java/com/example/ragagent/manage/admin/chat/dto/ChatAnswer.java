package com.example.ragagent.manage.admin.chat.dto;

import java.util.List;

import com.example.ragagent.manage.admin.chat.CitationHighlighter;

/**
 * 问答响应（接口契约 #15；功能设计 4.6）。
 *
 * @param answer    答案文本（拒答时为固定话术）
 * @param citations 引用列表（引用开关关 → 空；每条含文档/分段定位与原文，供"查看原文"抽屉）
 * @param refusal   拒答标记（true = 无依据拒答，未调用模型）
 * @param sessionId 会话标识（前端续接用）
 * @param traceId   本次检索 trace id（G8c 反馈关联；可能为 null）
 */
public record ChatAnswer(String answer, List<Citation> citations, boolean refusal, String sessionId,
                         Long traceId) {

    /** 兼容构造（G8b 前形态）：traceId=null。 */
    public ChatAnswer(String answer, List<Citation> citations, boolean refusal, String sessionId) {
        this(answer, citations, refusal, sessionId, null);
    }

    /**
     * 单条引用（答案中 [n] 序号 → 分段定位）。
     *
     * @param rank      引用编号 n（与答案中 [n] 对应；本次召回排名）
     * @param docId     文档 id
     * @param filename  文档名
     * @param chunkId   分段 id
     * @param chunkSeq  分段序号
     * @param content   分段原文（引用抽屉展示）
     * @param highlights 答案与原文句子级匹配得到的原文高亮区间（G8b；无命中为空列表）
     */
    public record Citation(int rank, Long docId, String filename,
                           Long chunkId, int chunkSeq, String content,
                           List<CitationHighlighter.TextRange> highlights,
                           String sourceRef, Integer contextSeqFrom, Integer contextSeqTo) {

        /** 兼容构造（B1-B 前形态）：无回指字段。 */
        public Citation(int rank, Long docId, String filename, Long chunkId, int chunkSeq,
                        String content, List<CitationHighlighter.TextRange> highlights) {
            this(rank, docId, filename, chunkId, chunkSeq, content, highlights, null, null, null);
        }

        /** 兼容构造（G8b 前形态）：无高亮。 */
        public Citation(int rank, Long docId, String filename,
                        Long chunkId, int chunkSeq, String content) {
            this(rank, docId, filename, chunkId, chunkSeq, content, List.of());
        }
    }
}
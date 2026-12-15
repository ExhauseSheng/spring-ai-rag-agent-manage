package com.example.ragagent.manage.admin.recall.dto;

import java.util.List;

/**
 * 召回测试出参（功能设计 4.4 结果区列：排名/分数/来源文档/分段序号/内容）。
 *
 * @param topN     本次实际生效的取回条数（临时参数回落后的值，前端展示用）
 * @param threshold 本次实际生效的阈值
 * @param hits     命中列表（按分数降序，rank 从 1 起；空 = 无命中空态）
 */
public record RecallResult(int topN, double threshold, List<Hit> hits) {

    /**
     * 单条命中。
     *
     * @param rank     排名（1 起，过滤已删分段后重排）
     * @param score    相似度分数（COSINE，0~1 越高越相似）
     * @param docId    来源文档 id
     * @param filename 来源文档名（DB 联查权威值）
     * @param chunkSeq 分段序号（DB 联查权威值）
     * @param chunkId  分段 id（前端"查看原文"定位用）
     * @param content  分段内容（DB 权威值——即使向量残留旧文，展示也以库内为准）
     */
    public record Hit(int rank, double score, Long docId, String filename,
                      int chunkSeq, Long chunkId, String content) {
    }
}

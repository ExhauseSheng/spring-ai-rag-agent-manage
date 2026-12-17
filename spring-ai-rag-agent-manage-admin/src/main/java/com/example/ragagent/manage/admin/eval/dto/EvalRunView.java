package com.example.ragagent.manage.admin.eval.dto;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 评测运行出参（分页与详情共用；count 字段 int）。 */
public record EvalRunView(
        Long id,
        Long datasetId,
        String label,
        String status,
        Map<String, Object> config,
        Map<String, Object> metrics,
        LocalDateTime startedAt,
        LocalDateTime finishedAt,
        Long createdBy,
        List<CaseView> cases) {

    /** 逐题结果（详情才有）。 */
    public record CaseView(Long caseId, String qid, String difficulty, String question,
                           boolean passed, int rank, int latencyMs,
                           List<Map<String, Object>> hits) {
    }
}
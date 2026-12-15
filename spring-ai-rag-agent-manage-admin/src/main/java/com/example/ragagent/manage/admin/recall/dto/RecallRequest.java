package com.example.ragagent.manage.admin.recall.dto;

import jakarta.validation.constraints.NotBlank;

/**
 * 召回测试入参（功能设计 4.4；排期 M3 #2）。
 *
 * @param question 测试问题（必填）
 * @param topN     临时取回条数（可空 → 库配置/默认 5；仅当次生效，不写库）
 * @param threshold 临时相似度阈值（可空 → 库配置/默认 0.50；仅当次生效）
 */
public record RecallRequest(
        @NotBlank(message = "请输入问题") String question,
        Integer topN,
        Double threshold) {
}

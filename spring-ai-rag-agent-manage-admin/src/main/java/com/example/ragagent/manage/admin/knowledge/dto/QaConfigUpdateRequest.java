package com.example.ragagent.manage.admin.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 问答配置写入（接口契约 #14，仅管理员）。
 *
 * @param systemPrompt     系统提示词（必填非空）
 * @param topN             召回条数 1~20
 * @param threshold        相似度阈值 0~1，两位小数
 * @param citationEnabled  引用开关（null=保持原值）
 * @param refusalEnabled   拒答开关：仅允许 true/缺省；传 false → 400（接口层强制开）
 */
public record QaConfigUpdateRequest(
        @NotBlank(message = "系统提示词不能为空") String systemPrompt,
        @NotNull(message = "TopN 不能为空") Integer topN,
        @NotNull(message = "相似度阈值不能为空") Double threshold,
        Boolean citationEnabled,
        Boolean refusalEnabled) {
}

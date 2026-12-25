package com.example.ragagent.manage.admin.knowledge.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

/**
 * 问答配置写入（接口契约 #14，仅管理员）。
 *
 * <p>S45 新增检索策略三项（全部可空，null = 不修改/跟随全局）：
 * {@code retrievalMode}（vector/hybrid）、{@code rerankEnabled}、
 * {@code preset}（doc/table/custom，纯便捷快捷；后端展开为显式值落库，库里不存预设名）。</p>
 *
 * @param systemPrompt     系统提示词（必填非空）
 * @param topN             召回条数 1~20
 * @param threshold        相似度阈值 0~1，两位小数
 * @param citationEnabled  引用开关（null=保持原值）
 * @param refusalEnabled   拒答开关：仅允许 true/缺省；传 false → 400（接口层强制开）
 * @param retrievalMode    检索方式（null=保持原值；vector/hybrid）
 * @param rerankEnabled    精排开关（null=保持原值）
 * @param preset           预设快捷（null=不用预设；doc/table/custom/inherit）
 * @param queryRewriteMode Query 改写三态（null=保持原值；inherit/on/off；B1/V15）
 */
public record QaConfigUpdateRequest(
        @NotBlank(message = "系统提示词不能为空") String systemPrompt,
        @NotNull(message = "TopN 不能为空") Integer topN,
        @NotNull(message = "相似度阈值不能为空") Double threshold,
        Boolean citationEnabled,
        Boolean refusalEnabled,
        String retrievalMode,
        Boolean rerankEnabled,
        String preset,
        String queryRewriteMode) {

    /** 兼容构造（B1 前形态）：不带 Query 改写三态。 */
    public QaConfigUpdateRequest(String systemPrompt, Integer topN, Double threshold,
                                 Boolean citationEnabled, Boolean refusalEnabled,
                                 String retrievalMode, Boolean rerankEnabled, String preset) {
        this(systemPrompt, topN, threshold, citationEnabled, refusalEnabled,
                retrievalMode, rerankEnabled, preset, null);
    }

    /** 兼容构造（S45 前形态）：不带检索策略。 */
    public QaConfigUpdateRequest(String systemPrompt, Integer topN, Double threshold,
                                 Boolean citationEnabled, Boolean refusalEnabled) {
        this(systemPrompt, topN, threshold, citationEnabled, refusalEnabled, null, null, null);
    }
}

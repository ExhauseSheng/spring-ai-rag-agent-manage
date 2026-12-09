package com.example.ragagent.manage.admin.knowledge.dto;

import com.example.ragagent.manage.admin.chunk.SplitParams;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 知识库新建/编辑入参。M2 起携带库级默认分段策略（功能设计 4.1 表单"分段策略"列；
 * 上传弹窗带出该默认值，仅影响新上传文档）。
 *
 * <p>策略字段全部可空：不传 → 沿用内置默认（RECURSIVE 500/50/2 级），
 * M1 旧调用方（只传 name/description）行为不变，向后兼容。</p>
 */
public record KbUpsertRequest(
        @NotBlank(message = "知识库名称不能为空") @Size(max = 50, message = "名称最长50字符") String name,
        @Size(max = 500, message = "描述最长500字符") String description,
        String defaultStrategy,
        Integer defaultTargetLength,
        Integer defaultOverlap,
        Integer defaultHeadingLevel) {

    /** M1 兼容构造：仅名称+描述（等价于全部策略字段走默认）。 */
    public KbUpsertRequest(String name, String description) {
        this(name, description, null, null, null, null);
    }

    /**
     * 解析为已断言的策略参数（空字段逐层回落内置默认；
     * 越界值经 SplitParams.of 抛 400 并携带范围文案）。
     */
    public SplitParams resolvedParams() {
        SplitParams d = SplitParams.defaults();
        return SplitParams.of(
                defaultTargetLength != null ? defaultTargetLength : d.targetLength(),
                defaultOverlap != null ? defaultOverlap : d.overlap(),
                defaultHeadingLevel != null ? defaultHeadingLevel : d.headingLevel());
    }

    /** 策略名规范化：空 → 默认策略；未知值 → 默认（SplitStrategyType.from 兜底）。 */
    public String resolvedStrategy() {
        return com.example.ragagent.manage.admin.chunk.SplitStrategyType.from(defaultStrategy).name();
    }
}

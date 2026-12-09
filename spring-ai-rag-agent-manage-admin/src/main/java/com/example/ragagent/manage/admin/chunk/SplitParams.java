package com.example.ragagent.manage.admin.chunk;

import com.example.ragagent.manage.admin.common.BizException;

/**
 * 分段策略参数 + 入口断言（功能设计 4.2 参数范围；技术报告 §3.5"参数越界入口断言"）。
 *
 * <p>范围（业务规则，唯一裁决处）：
 * <ul>
 *   <li>targetLength（目标长度/最大段长）：100 ~ 2000 字</li>
 *   <li>overlap（重叠长度）：0 ~ 500 字，且必须 &lt; targetLength</li>
 *   <li>headingLevel（切分到几级标题）：1 ~ 6（默认 2，对应"到二级标题"）</li>
 * </ul>
 * 校验失败抛 BizException(400)，消息携带具体范围，前端直接透传展示。</p>
 *
 * @param targetLength  目标长度（RECURSIVE/FIXED）或最大段长（PARAGRAPH）
 * @param overlap       重叠长度（仅 RECURSIVE/FIXED 生效）
 * @param headingLevel  切分到几级标题（仅 HEADING 生效）
 */
public record SplitParams(int targetLength, int overlap, int headingLevel) {

    public static final int TARGET_MIN = 100;
    public static final int TARGET_MAX = 2000;
    public static final int OVERLAP_MIN = 0;
    public static final int OVERLAP_MAX = 500;
    public static final int HEADING_LEVEL_MIN = 1;
    public static final int HEADING_LEVEL_MAX = 6;

    /** 默认参数（功能设计 4.2 默认值列：500 / 50 / 到二级）。 */
    public static SplitParams defaults() {
        return new SplitParams(500, 50, 2);
    }

    /**
     * 构造并执行全量断言。所有策略统一走此入口——即使某参数对该策略不生效
     * （如 HEADING 不用 overlap），也要求合法，避免脏数据入库后在别处爆雷。
     */
    public static SplitParams of(int targetLength, int overlap, int headingLevel) {
        if (targetLength < TARGET_MIN || targetLength > TARGET_MAX) {
            throw new BizException(400, "目标长度需在 " + TARGET_MIN + "~" + TARGET_MAX + " 字之间");
        }
        if (overlap < OVERLAP_MIN || overlap > OVERLAP_MAX) {
            throw new BizException(400, "重叠长度需在 " + OVERLAP_MIN + "~" + OVERLAP_MAX + " 字之间");
        }
        if (overlap >= targetLength) {
            throw new BizException(400, "重叠长度必须小于目标长度");
        }
        if (headingLevel < HEADING_LEVEL_MIN || headingLevel > HEADING_LEVEL_MAX) {
            throw new BizException(400, "标题层级需在 " + HEADING_LEVEL_MIN + "~" + HEADING_LEVEL_MAX + " 级之间");
        }
        return new SplitParams(targetLength, overlap, headingLevel);
    }
}

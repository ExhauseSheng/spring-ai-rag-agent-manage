package com.example.ragagent.manage.admin.document;

import com.example.ragagent.manage.admin.common.BizException;

/**
 * 文档解析状态机（功能设计 4.2"解析状态机"）。
 *
 * <pre>
 * 上传完成 → PARSING → SUCCESS（生成分段）
 *                   ↘ FAILED（记录失败原因，可"重新解析"）
 * SUCCESS/FAILED → PARSING（重新解析：沿用文档自身策略，成功后替换旧分段）
 * PARSING 中禁止：重新解析、删除（提示"任务进行中"）
 * </pre>
 *
 * <p>非法迁移统一在此拦截（409），并有单测覆盖（排期 M2 工程验收项）。</p>
 */
public enum ParseStatus {

    PARSING, SUCCESS, FAILED;

    /** 是否终态（允许重新解析/删除）。 */
    public boolean isTerminal() {
        return this != PARSING;
    }

    /** 校验迁移合法性；非法迁移抛 409（并发下解析中重复触发的兜底防线）。 */
    public ParseStatus transitionTo(ParseStatus target) {
        boolean legal = switch (this) {
            case PARSING -> target == SUCCESS || target == FAILED;
            // 重新解析：终态回到解析中（PARSING→PARSING 非法——禁止重入）
            case SUCCESS, FAILED -> target == PARSING;
        };
        if (!legal) {
            throw new BizException(409, "非法状态迁移: " + this + " → " + target);
        }
        return target;
    }

    /** 解析中禁止删除/重解析的统一提示（前端 toast 与 curl 共用同一文案）。 */
    public void assertNotParsing() {
        if (this == PARSING) {
            throw new BizException(409, "任务进行中，请稍后再试");
        }
    }

    public static ParseStatus from(String value) {
        if (value == null || value.isBlank()) {
            return PARSING;
        }
        try {
            return valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            // 脏数据按"解析中"处理最保守：阻止删除/重解析，避免误操作丢数据
            return PARSING;
        }
    }
}

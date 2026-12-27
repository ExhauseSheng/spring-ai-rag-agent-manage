package com.example.ragagent.manage.admin.table.tool;

import java.util.List;

import com.example.ragagent.manage.admin.table.TableSearchService.TableHit;

/**
 * 意图分类器（LLM 兜底；设计 §5.1 第 7 步）：只在弱规则 + probe 未决时调用，最多 1 次。
 *
 * <p>B2 只定义接口：**默认没有实现 bean** → 意图门直接跳过（等价关闭）；B6 才接入 DeepSeek 实现。
 * 实现方自己负责超时/失败回退（抛异常按“非表题”处理），且只能看候选表的 caption/列名，不看行值。</p>
 */
public interface ToolIntentClassifier {

    /** 开关（实现 bean 存在但自身关闭时也返回 false）。 */
    boolean isEnabled();

    /** 一次分类；异常视为不确定（门回退 RAG）。 */
    Verdict classify(String question, List<TableHit> candidates);

    /** 分类结论。 */
    enum Verdict {
        TABLE, NOT_TABLE, UNCERTAIN
    }
}
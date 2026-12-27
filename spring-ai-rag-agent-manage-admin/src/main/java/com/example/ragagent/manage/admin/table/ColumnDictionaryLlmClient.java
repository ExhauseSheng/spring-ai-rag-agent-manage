package com.example.ragagent.manage.admin.table;

import java.util.List;

/**
 * A5 LLM 兜底（默认关）。只在规则判定仍 needs_review 且有表头时调用。
 *
 * <p><b>隐私契约</b>：调用方只传「表头文本 + 最多 3 个脱敏样例」；不许传 kb_id/文件名/caption/
 * 行号；返回值 confidence 必须 ≤0.75；异常/超时/非法 JSON 由服务层吞掉并保持 NEEDS_REVIEW。</p>
 */
public interface ColumnDictionaryLlmClient {

    String provider();

    /** 建议（canonical 可为空，type/group 走枚举校验）。 */
    record Suggestion(String canonical, String type, String group, double confidence) {
    }

    Suggestion suggest(String headerText, List<String> maskedSamples) throws Exception;
}
package com.example.ragagent.manage.admin.eval.dto;

import java.util.List;
import java.util.Map;

/**
 * 评测数据集导入（G4）：body 形状与 docs/eval/golden-set-v1.json **完全一致**，
 * 因此可以直接 `curl --data-binary @docs/eval/golden-set-v1.json` 导入。
 * 字段：dataset|name、version、description、questions[]（id/difficulty/question/kb_id/
 * expected_spans|answer_span/match_mode/expected_chunk_ids/expected_doc_ids/note）。
 */
public record EvalDatasetImportRequest(
        @com.fasterxml.jackson.annotation.JsonAlias({"dataset", "name"}) String name,
        String version,
        String description,
        @com.fasterxml.jackson.annotation.JsonAlias({"questions", "cases"}) List<Map<String, Object>> questions) {
}
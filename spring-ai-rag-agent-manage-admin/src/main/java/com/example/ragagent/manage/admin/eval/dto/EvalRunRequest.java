package com.example.ragagent.manage.admin.eval.dto;

import java.util.Map;

/** 启动一次评测（G4）：可选 config 覆盖 retrieval 参数（run 结束后自动还原）。 */
public record EvalRunRequest(Long datasetId, String label, Map<String, Object> config) {
}
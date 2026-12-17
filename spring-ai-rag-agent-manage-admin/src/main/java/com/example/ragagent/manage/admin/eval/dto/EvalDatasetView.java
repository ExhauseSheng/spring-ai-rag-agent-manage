package com.example.ragagent.manage.admin.eval.dto;

import java.time.LocalDateTime;

/**
 * 评测数据集列表出参（P1.1-S17 D）：id 为雪花 Long（JSON 字符串），caseCount 为 int。
 */
public record EvalDatasetView(Long id, String name, String version, String description,
                              int caseCount, LocalDateTime createdAt) {
}
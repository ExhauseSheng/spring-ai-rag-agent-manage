package com.example.ragagent.manage.admin.knowledge.dto;

import java.util.List;

/**
 * 批量删除知识库入参（雪花 id 以前端字符串形式传入，Jackson 可反序列化为 Long）。
 * 去重与 1–100 条上限在 Service 内校验（需求口径：去重后计数）。
 */
public record BatchDeleteRequest(List<Long> ids) {
}
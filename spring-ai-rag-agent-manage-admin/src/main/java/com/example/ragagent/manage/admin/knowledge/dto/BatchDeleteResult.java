package com.example.ragagent.manage.admin.knowledge.dto;

import java.util.List;

/**
 * 批量删除结果（逐条尽力语义）：单条失败不阻断整批，整体仍返回 code=0。
 *
 * @param requested 去重后的请求条数
 * @param deleted   成功删除条数
 * @param failures  失败明细（id / 状态码 / 原因）
 */
public record BatchDeleteResult(
        int requested,
        int deleted,
        List<Failure> failures) {

    public record Failure(Long id, int code, String message) {
    }
}
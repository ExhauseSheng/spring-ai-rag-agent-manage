package com.example.ragagent.manage.admin.dashboard.dto;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 首页概览（M5-T2）。
 *
 * <p><b>计数字段全部为 int</b>：全局 Jackson 把 Long/long 序列化成字符串（M2-007/008 教训），
 * 因此 SQL COUNT 取 Long 后显式转 int，前端拿到的是 JSON number。</p>
 *
 * <p>id 仍为雪花 Long，经全局序列化定制输出字符串；列表空时返回空数组而非 null。</p>
 */
public record DashboardOverview(
        int kbCount,
        int docCount,
        int docFailedCount,
        int todayQaCount,
        List<RecentDocument> recentDocuments,
        List<FailedDocument> failedDocuments) {

    /** 最近上传（created_at DESC, id DESC，最多 5 条）。 */
    public record RecentDocument(
            Long id,
            String filename,
            Long kbId,
            String kbName,
            String status,
            LocalDateTime createdAt) {
    }

    /** 解析失败文档（失败卡片弹窗数据源，同一可见范围，最多 100 条）。 */
    public record FailedDocument(
            Long id,
            String filename,
            Long kbId,
            String kbName,
            String failReason,
            LocalDateTime createdAt) {
    }
}
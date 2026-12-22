package com.example.ragagent.manage.admin.ocr;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.stereotype.Component;

/**
 * 真显存不足的累计等待（S39 P1-2）：进程内存态、重启清零（已知限制）。
 *
 * <p>5s 重投会反复刷新 document.updated_at，30min PENDING 清扫抓不到“显存长期不足”；
 * 这里按 docId 记住首次不足时刻，累计超过 pending-timeout 由任务落 FAILED「显存资源超时」。
 * 只在 {@code LeaseOutcome.vramShort()} 时累计；有流量让路不累计。</p>
 */
@Component
public class VramWaitTracker {

    private final Map<Long, Long> since = new ConcurrentHashMap<>();

    /** 返回持续不足时长（毫秒）；首次记录返回 0。 */
    public long noteShort(Long docId, long now) {
        Long start = since.putIfAbsent(docId, now);
        return start == null ? 0L : Math.max(0L, now - start);
    }

    public void clear(Long docId) {
        since.remove(docId);
    }
}

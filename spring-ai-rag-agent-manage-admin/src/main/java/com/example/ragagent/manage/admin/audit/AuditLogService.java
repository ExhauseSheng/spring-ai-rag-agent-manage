package com.example.ragagent.manage.admin.audit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.audit.entity.AuditLog;

/**
 * 审计日志写入服务。
 *
 * <p>审计是旁路能力：<b>任何写入失败都不得让业务请求失败</b>，
 * 因此这里统一 try/catch 并记录 error 日志（T3 口径 3）。
 * 本服务不开启事务，避免审计失败污染业务事务的提交。</p>
 */
@Service
public class AuditLogService {

    private static final Logger log = LoggerFactory.getLogger(AuditLogService.class);

    private final AuditLogMapper auditLogMapper;

    public AuditLogService(AuditLogMapper auditLogMapper) {
        this.auditLogMapper = auditLogMapper;
    }

    public void write(AuditLog entry) {
        try {
            auditLogMapper.insert(entry);
        } catch (Exception e) {
            log.error("审计日志写入失败 eventType={} actorId={} targetIds={}",
                    entry == null ? null : entry.getEventType(),
                    entry == null ? null : entry.getActorId(),
                    entry == null ? null : entry.getTargetIds(), e);
        }
    }
}
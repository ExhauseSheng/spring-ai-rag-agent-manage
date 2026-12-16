package com.example.ragagent.manage.admin.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.audit.AuditLogService;
import com.example.ragagent.manage.admin.audit.entity.AuditLog;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.dto.BatchDeleteResult;
import com.example.ragagent.manage.admin.knowledge.dto.BatchDeleteResult.Failure;
import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

import tools.jackson.databind.ObjectMapper;

/**
 * 知识库批量删除（T3 口径 1/3）。
 *
 * <p><b>事务边界</b>：本类<b>不加 @Transactional</b>，循环内逐条调用注入的
 * {@link KnowledgeBaseService#delete(Long)}（走 Spring 代理），因此每条删除独立事务：
 * 单条失败已回滚，不影响已成功条目。级联语义完全复用单库删除，不另写一套。</p>
 *
 * <p><b>审计</b>：整批结束后写 1 条 audit_log；审计失败只记 error 日志，
 * 不影响删除结果（{@link AuditLogService#write} 内部已兜底）。</p>
 */
@Service
public class KnowledgeBaseBatchService {

    private static final Logger log = LoggerFactory.getLogger(KnowledgeBaseBatchService.class);

    /** 需求口径：去重后 1–100 条。 */
    static final int MAX_BATCH_SIZE = 100;

    private final KnowledgeBaseService kbService;
    private final AuditLogService auditLogService;
    private final UserMapper userMapper;
    private final ObjectMapper objectMapper;

    public KnowledgeBaseBatchService(KnowledgeBaseService kbService,
                                     AuditLogService auditLogService,
                                     UserMapper userMapper,
                                     ObjectMapper objectMapper) {
        this.kbService = kbService;
        this.auditLogService = auditLogService;
        this.userMapper = userMapper;
        this.objectMapper = objectMapper;
    }

    public BatchDeleteResult batchDelete(List<Long> ids, String ip) {
        long begin = System.currentTimeMillis();

        // 去重后校验 1–100（前端雪花 id 以字符串传入，Jackson 反序列化为 Long）
        List<Long> distinct = ids == null ? List.of()
                : ids.stream().filter(Objects::nonNull).distinct().toList();
        if (distinct.isEmpty()) {
            throw new BizException(400, "请选择要删除的知识库");
        }
        if (distinct.size() > MAX_BATCH_SIZE) {
            throw new BizException(400, "单次最多删除" + MAX_BATCH_SIZE + "个知识库");
        }

        int deleted = 0;
        List<Failure> failures = new ArrayList<>();
        for (Long id : distinct) {
            try {
                // 走代理 → KnowledgeBaseService.delete 的 @Transactional 生效，每条独立事务
                kbService.delete(id);
                deleted++;
            } catch (BizException e) {
                failures.add(new Failure(id, e.getStatus(), e.getMessage()));
            } catch (Exception e) {
                log.error("批量删除知识库失败 id={}", id, e);
                failures.add(new Failure(id, 500, "系统错误"));
            }
        }

        // 审计为旁路：任何异常都不得让删除请求失败
        try {
            auditLogService.write(buildAuditLog(distinct, deleted, failures,
                    System.currentTimeMillis() - begin, ip));
        } catch (Exception e) {
            log.error("审计日志构建/写入失败（删除请求结果不受影响）", e);
        }

        return new BatchDeleteResult(distinct.size(), deleted, failures);
    }

    private AuditLog buildAuditLog(List<Long> ids, int deleted, List<Failure> failures,
                                   long costMs, String ip) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        Long actorId = auth != null && auth.getPrincipal() instanceof Long uid ? uid : null;
        String actorRole = auth == null ? null : auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .filter(a -> a.startsWith("ROLE_"))
                .map(a -> a.substring("ROLE_".length()))
                .findFirst()
                .orElse(null);
        String actorUsername = null;
        if (actorId != null) {
            SysUser user = userMapper.selectById(actorId);
            actorUsername = user == null ? null : user.getUsername();
        }

        AuditLog entry = new AuditLog();
        entry.setEventType("KB_BATCH_DELETE");
        entry.setActorId(actorId);
        entry.setActorUsername(actorUsername);
        entry.setActorRole(actorRole);
        entry.setTargetType("KNOWLEDGE_BASE");
        entry.setTargetIds(toJson(ids));
        entry.setResult(failures.isEmpty() ? "SUCCESS" : (deleted == 0 ? "FAIL" : "PARTIAL"));
        entry.setDeletedCount(deleted);
        entry.setFailedCount(failures.size());
        entry.setFailDetail(failures.isEmpty() ? null : toJson(failures));
        entry.setIp(ip);
        entry.setCostMs(costMs);
        return entry;
    }

    /** JSON 序列化兜底：审计字段永不让请求失败，失败时退回可读的字符串形式。 */
    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            log.warn("审计字段 JSON 序列化失败，退回 toString：{}", e.getMessage());
            return String.valueOf(value);
        }
    }
}
package com.example.ragagent.manage.admin.knowledge;

import java.math.BigDecimal;
import java.time.LocalDateTime;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.audit.AuditLogService;
import com.example.ragagent.manage.admin.audit.entity.AuditLog;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.gpu.GpuBudgetGuard;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigUpdateRequest;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigView;
import com.example.ragagent.manage.admin.knowledge.entity.KbQaConfig;
import com.example.ragagent.manage.admin.retrieval.RetrievalPolicyResolver;
import com.example.ragagent.manage.admin.retrieval.RetrievalProperties;
import com.example.ragagent.manage.admin.user.entity.SysUser;
import com.example.ragagent.manage.admin.user.UserMapper;

/**
 * 问答配置读写（排期 M3 #3；功能设计 4.5；接口契约 #14）。
 *
 * <p>五项配置：系统提示词 / TopN / 相似度阈值 / 引用开关 / 拒答开关。
 * 已拍板决策：引用开关允许管理员关（默认开）；<b>拒答开关 P0 强制开</b>——
 * 界面置灰，接口层拒绝写 false（curl 强改同样被拒）。</p>
 *
 * <p>每库一行（kb_qa_config），无行时读返回内置默认（懒创建）；
 * 保存即生效——所有读取直查库、不设缓存。</p>
 */
@Service
public class QaConfigService {

    private static final Logger log = LoggerFactory.getLogger(QaConfigService.class);

    /** 功能设计 4.5 默认模板（"恢复默认"数据源；经 QaConfigView 下发前端）。 */
    public static final String DEFAULT_SYSTEM_PROMPT =
            "你是一个企业知识库问答助手。仅依据用户提供的知识分段回答问题；\n"
                    + "- 答案中的关键结论用 [数字] 标注引用序号\n"
                    + "- 知识分段不足以回答时，明确回复\"知识库中未找到相关内容\"，不得编造\n"
                    + "- 使用与用户提问相同的语言回答";

    private static final int DEFAULT_TOP_N = 5;
    private static final double DEFAULT_THRESHOLD = 0.50;
    private static final int MAX_TOP_N = 20;
    /** 提示词长度上限（防滥用；功能设计未规定，取宽松值）。 */
    private static final int MAX_PROMPT_LENGTH = 5000;

    private final KbQaConfigMapper configMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final UserMapper userMapper;
    private final JdbcTemplate jdbc;
    private final RetrievalPolicyResolver policyResolver;
    private final GpuBudgetGuard gpuGuard;
    private final AuditLogService auditLogService;

    public QaConfigService(KbQaConfigMapper configMapper, KnowledgeBaseMapper kbMapper,
                           UserMapper userMapper, JdbcTemplate jdbc,
                           RetrievalPolicyResolver policyResolver, GpuBudgetGuard gpuGuard,
                           AuditLogService auditLogService) {
        this.configMapper = configMapper;
        this.kbMapper = kbMapper;
        this.userMapper = userMapper;
        this.jdbc = jdbc;
        this.policyResolver = policyResolver;
        this.gpuGuard = gpuGuard;
        this.auditLogService = auditLogService;
    }

    /** 生效参数快照（召回测试/问答共用；无配置行回落内置默认）。 */
    public record Effective(int topN, double threshold, KbQaConfig row) {
        /** 兼容构造（旧调用/测试）：无 row，调用方不得依赖 KB 级策略。 */
        public Effective(int topN, double threshold) {
            this(topN, threshold, null);
        }
    }

    /**
     * 问答全量生效快照（M4 编排需要提示词/引用开关/拒答开关）；
     * 与 {@link #effective} 一样不做权限校验（调用方已校验），拒答恒为强制开。
     */
    public record Full(String systemPrompt, int topN, double threshold,
                       boolean citationEnabled, boolean refusalEnabled) {
    }

    // ===== 读 =====

    /** 读配置（按授权：管理员短路，普通用户须有库授权——只读页数据源）。 */
    public QaConfigView get(Long kbId) {
        requireVisible(kbId);
        return view(configMapper.selectById(kbId));
    }

    /**
     * 召回/问答取生效参数（<b>不做权限校验</b>——调用方已校验，避免重复查授权表）。
     * 保存即生效：每次直查库，无缓存。
     *
     * <p>S44：一次主键查询同时返回 topN/threshold 与原始 row，供 RecallService
     * 用 row 解析检索策略，不再 effective()+resolve() 两次 select；kbId=null 与旧语义一致（row=null）。</p>
     */
    public Effective effective(Long kbId) {
        KbQaConfig row = kbId == null ? null : configMapper.selectById(kbId);
        if (row == null) {
            return new Effective(DEFAULT_TOP_N, DEFAULT_THRESHOLD, null);
        }
        return new Effective(row.getTopN(), row.getSimilarityThreshold().doubleValue(), row);
    }

    /** 问答编排用全量生效快照（无配置行回落默认；拒答开关恒定 true——P0 强制开）。 */
    public Full effectiveFull(Long kbId) {
        QaConfigView view = basicView(configMapper.selectById(kbId));
        return new Full(view.systemPrompt(), view.topN(), view.threshold(),
                view.citationEnabled(), view.refusalEnabled());
    }

    // ===== 写（仅管理员，Controller @PreAuthorize 兜底） =====

    /** 保存配置（upsert）；拒答开关强制开、越界参数拒绝。 */
    public QaConfigView update(Long kbId, QaConfigUpdateRequest req) {
        if (kbMapper.selectById(kbId) == null) {
            throw new BizException(404, "知识库不存在");
        }
        // 拒答开关接口层强制开（已拍板决策 2：界面置灰 + curl 强改被拒的后端防线）
        if (Boolean.FALSE.equals(req.refusalEnabled())) {
            throw new BizException(400, "拒答开关强制开启，不可关闭");
        }
        validate(req);

        // S45：预设展开成显式值（库里不存 doc/table 字样）；custom/空 → 使用显式字段
        String requestedMode = normalizeMode(req.retrievalMode());
        Boolean requestedRerank = req.rerankEnabled();
        RewriteUpdate requestedRewrite = parseQueryRewriteMode(req.queryRewriteMode());
        boolean clearPolicy = false;
        String preset = req.preset() == null ? null : req.preset().trim().toLowerCase(java.util.Locale.ROOT);
        if (preset != null && !preset.isEmpty()) {
            switch (preset) {
                case "doc" -> {
                    requestedMode = "vector";
                    requestedRerank = Boolean.TRUE;
                }
                case "table" -> {
                    requestedMode = "hybrid";
                    requestedRerank = Boolean.FALSE;
                }
                case "custom" -> {
                    // 两项各自可选（null=不修改/跟随全局）
                }
                case "inherit" -> {
                    // 恢复“跟随全局”：显式清空检索策略三列（NULL 语义）
                    requestedMode = null;
                    requestedRerank = null;
                    requestedRewrite = RewriteUpdate.INHERIT;
                    clearPolicy = true;
                }
                default -> throw new BizException(400, "预设仅支持 doc / table / custom / inherit");
            }
        }

        KbQaConfig row = configMapper.selectById(kbId);
        boolean created = row == null;
        Integer oldQueryRewrite = row == null ? null : row.getQueryRewriteEnabled();
        // 库体检：只在“会改变 mode”的写入（新建 / retrieval_mode 值变化）且目标为 hybrid 时拦截
        boolean modeChanged = requestedMode != null
                && (created || !requestedMode.equals(normalizeMode(row.getRetrievalMode())));
        if (modeChanged && "hybrid".equals(requestedMode)) {
            int chunks = chunkCount(kbId);
            int min = policyResolver.getProps().getHybridMinChunks();
            if (chunks < min) {
                throw new BizException(400, "该知识库仅 " + chunks + " 个片段，混合检索需要至少 "
                        + min + " 个，建议用文档型");
            }
        }
        if (created) {
            row = new KbQaConfig();
            row.setKbId(kbId);
            row.setRefusalEnabled(1); // 恒开
        }
        row.setSystemPrompt(req.systemPrompt().strip());
        row.setTopN(req.topN());
        row.setSimilarityThreshold(BigDecimal.valueOf(req.threshold()));
        if (req.citationEnabled() != null) {
            row.setCitationEnabled(req.citationEnabled() ? 1 : 0);
        } else if (created) {
            row.setCitationEnabled(1); // 默认开
        }
        if (clearPolicy) {
            row.setRetrievalMode(null);
            row.setRerankEnabled(null);
        } else {
            if (requestedMode != null) {
                row.setRetrievalMode(requestedMode);
            }
            if (requestedRerank != null) {
                row.setRerankEnabled(requestedRerank ? 1 : 0);
            }
        }
        switch (requestedRewrite) {
            case INHERIT -> row.setQueryRewriteEnabled(null);
            case ON -> row.setQueryRewriteEnabled(1);
            case OFF -> row.setQueryRewriteEnabled(0);
            case KEEP -> {
                // 保持原值（V15 三态；null 表示跟随全局）
            }
        }
        row.setUpdatedBy(currentUid());
        if (created) {
            configMapper.insert(row);
        } else {
            configMapper.updateById(row);
        }
        log.info("问答配置保存 kbId={} topN={} threshold={} citation={} retrievalMode={} rerank={} queryRewrite={}（{}）",
                kbId, row.getTopN(), row.getSimilarityThreshold(), row.getCitationEnabled(),
                row.getRetrievalMode(), row.getRerankEnabled(), row.getQueryRewriteEnabled(),
                created ? "新建" : "更新");
        if (created || !java.util.Objects.equals(oldQueryRewrite, row.getQueryRewriteEnabled())) {
            writeQueryRewriteAudit(kbId, oldQueryRewrite, row.getQueryRewriteEnabled());
        }
        return view(configMapper.selectById(kbId));
    }

    // ===== 内部 =====

    /** Query 改写三态更新（B1/V15）：NULL=跟随全局 / 1=强制开 / 0=强制关。 */
    private enum RewriteUpdate { KEEP, INHERIT, ON, OFF }

    private static RewriteUpdate parseQueryRewriteMode(String value) {
        if (value == null || value.isBlank()) {
            return RewriteUpdate.KEEP;
        }
        String mode = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (mode) {
            case "inherit" -> RewriteUpdate.INHERIT;
            case "on", "true", "1" -> RewriteUpdate.ON;
            case "off", "false", "0" -> RewriteUpdate.OFF;
            default -> throw new BizException(400, "查询改写仅支持 inherit / on / off");
        };
    }

    /** 规范化检索方式；非法值直接 400（不写库）。 */
    private static String normalizeMode(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String mode = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (!"vector".equals(mode) && !"hybrid".equals(mode)) {
            throw new BizException(400, "检索方式仅支持 vector / hybrid");
        }
        return mode;
    }

    /** 该库片段数（库体检口径：document_chunk join document by kb_id）。 */
    private int chunkCount(Long kbId) {
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM document_chunk c JOIN document d ON d.id = c.doc_id WHERE d.kb_id = ?",
                Integer.class, kbId);
        return n == null ? 0 : n;
    }

    /** 越界校验（与召回测试临时参数同源口径；Service 是最终边界，全部规则在此兜底）。 */
    private void validate(QaConfigUpdateRequest req) {
        // M3-001 修复：空提示词校验下沉到 Service——DTO 上的 @NotBlank 只在 HTTP
        // 入口（@Valid）生效，Service 被直调/被其他调用方复用时不经过注解校验；
        // 且后续 strip() 传 null 会 NPE。文案与入口注解保持一致（"系统提示词不能为空"）。
        if (req.systemPrompt() == null || req.systemPrompt().isBlank()) {
            throw new BizException(400, "系统提示词不能为空");
        }
        if (req.topN() < 1 || req.topN() > MAX_TOP_N) {
            throw new BizException(400, "TopN 需在 1~" + MAX_TOP_N + " 之间");
        }
        double t = req.threshold();
        if (t < 0 || t > 1) {
            throw new BizException(400, "相似度阈值需在 0~1 之间");
        }
        // 两位小数（功能设计 4.5 类型约定）；Double.toString 无精度噪声（0.5→"0.5"）
        if (BigDecimal.valueOf(t).stripTrailingZeros().scale() > 2) {
            throw new BizException(400, "相似度阈值最多保留两位小数");
        }
        if (req.systemPrompt().strip().length() > MAX_PROMPT_LENGTH) {
            throw new BizException(400, "系统提示词最长 " + MAX_PROMPT_LENGTH + " 字");
        }
    }

    /** 读接口出参（含库体检：片段数与 warning；每次 GET 一次 COUNT，可接受）。 */
    private QaConfigView view(KbQaConfig row) {
        Long kbId = row == null ? null : row.getKbId();
        int chunks = kbId == null ? 0 : chunkCount(kbId);
        return buildView(row, chunks);
    }

    /** 内部快照（问答/召回用，不做片段计数，避免每轮问答多一次 COUNT）。 */
    private QaConfigView basicView(KbQaConfig row) {
        return buildView(row, 0);
    }

    private QaConfigView buildView(KbQaConfig row, int chunks) {
        RetrievalPolicyResolver.Policy eff = RetrievalPolicyResolver.from(row, policyResolver.getProps());
        String explicitMode = row == null ? null : row.getRetrievalMode();
        Boolean explicitRerank = row == null || row.getRerankEnabled() == null
                ? null : row.getRerankEnabled() == 1;
        Boolean explicitRewrite = row == null || row.getQueryRewriteEnabled() == null
                ? null : row.getQueryRewriteEnabled() == 1;
        boolean effectiveRewrite = eff.queryRewriteEnabled();
        // 预设只按“显式两列”反推（P2）：若用生效值反推，只在 rerank 一列显式、mode 仍 NULL 时
        // 会被误显示成 doc/table，用户直接保存就把 mode 悄悄固化成全局值、不再跟随全局。
        String preset;
        if (explicitMode == null && explicitRerank == null) {
            preset = "inherit";
        } else if ("vector".equalsIgnoreCase(explicitMode) && Boolean.TRUE.equals(explicitRerank)) {
            preset = "doc";
        } else if ("hybrid".equalsIgnoreCase(explicitMode) && Boolean.FALSE.equals(explicitRerank)) {
            preset = "table";
        } else {
            preset = "custom";
        }
        int min = policyResolver.getProps().getHybridMinChunks();
        int warn = policyResolver.getProps().getHybridWarnChunks();
        String warning = null;
        if (eff.mode() == RetrievalProperties.Mode.HYBRID && chunks > 0 && chunks < warn) {
            warning = chunks < min
                    ? "该知识库仅 " + chunks + " 个片段，混合检索需要至少 " + min + " 个，建议用文档型"
                    : "片段较少（" + chunks + " 个），混合检索效果可能不稳定";
        }
        // S41：配置了 rerank 但当前无可用显卡 → 生效值必须回落 false 并明确告知，
        // 不能让库配置页显示“已开启”却静默不做事（app.gpu.enabled=false 时 allows 恒 true，不提示）
        boolean effectiveRerank = eff.rerankEnabled();
        if (effectiveRerank && !gpuGuard.allows(GpuBudgetGuard.RERANK_REQUIRED_MIB)) {
            effectiveRerank = false;
            warning = warning == null
                    ? GpuBudgetGuard.RERANK_DISABLED_NO_GPU
                    : warning + "；" + GpuBudgetGuard.RERANK_DISABLED_NO_GPU;
        }
        if (row == null) {
            return new QaConfigView(DEFAULT_SYSTEM_PROMPT, DEFAULT_TOP_N, DEFAULT_THRESHOLD,
                    true, true, DEFAULT_SYSTEM_PROMPT,
                    null, null, preset, eff.mode().name().toLowerCase(java.util.Locale.ROOT),
                    effectiveRerank, null, effectiveRewrite, chunks, min, warn, warning);
        }
        return new QaConfigView(
                row.getSystemPrompt(),
                row.getTopN(),
                row.getSimilarityThreshold().doubleValue(),
                row.getCitationEnabled() != null && row.getCitationEnabled() == 1,
                row.getRefusalEnabled() == null || row.getRefusalEnabled() == 1,
                DEFAULT_SYSTEM_PROMPT,
                explicitMode, explicitRerank, preset,
                eff.mode().name().toLowerCase(java.util.Locale.ROOT), effectiveRerank,
                explicitRewrite, effectiveRewrite,
                chunks, min, warn, warning);
    }

    /** 可见性（与文档/召回接口同语义）。 */
    private void requireVisible(Long kbId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
            if (kbMapper.selectById(kbId) == null) {
                throw new BizException(404, "知识库不存在");
            }
            return;
        }
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                Integer.class, kbId, uid);
        if (n == null || n == 0) {
            throw new BizException(403, "无权限");
        }
    }

    /**
     * 审计 Query 改写旧值→新值（B1）。审计表没有通用 detail 列，沿用 fail_detail 承载；
     * 审计失败由 {@link AuditLogService#write} 自行吞掉，绝不影响配置保存。
     */
    private void writeQueryRewriteAudit(Long kbId, Integer oldValue, Integer newValue) {
        Long uid = currentUid();
        SysUser user = uid == null ? null : userMapper.selectById(uid);
        AuditLog entry = new AuditLog();
        entry.setEventType("KB_QA_CONFIG_QUERY_REWRITE_UPDATE");
        entry.setActorId(uid);
        entry.setActorUsername(user == null ? null : user.getUsername());
        entry.setActorRole(user == null ? null : user.getRole());
        entry.setTargetType("KB_QA_CONFIG");
        entry.setTargetIds("[" + kbId + "]");
        entry.setResult("SUCCESS");
        entry.setDeletedCount(0);
        entry.setFailedCount(0);
        entry.setFailDetail("{\"queryRewriteEnabled\":{\"old\":" + jsonInt(oldValue)
                + ",\"new\":" + jsonInt(newValue) + "}}");
        entry.setCreatedAt(LocalDateTime.now());
        auditLogService.write(entry);
    }

    private static String jsonInt(Integer value) {
        return value == null ? "null" : String.valueOf(value);
    }

    private Long currentUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        if (auth == null || !(auth.getPrincipal() instanceof Long uid)) {
            return null;
        }
        SysUser u = userMapper.selectById(uid);
        return u == null ? uid : u.getId();
    }
}

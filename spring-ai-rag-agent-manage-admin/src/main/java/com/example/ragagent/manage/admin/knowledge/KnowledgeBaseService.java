package com.example.ragagent.manage.admin.knowledge;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.dto.KbPage;
import com.example.ragagent.manage.admin.knowledge.dto.KbUpsertRequest;
import com.example.ragagent.manage.admin.knowledge.dto.KbView;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * 知识库管理（M1 CRUD + M2 增量：默认分段策略、真实计数、删除级联文档与分段）。
 */
@Service
public class KnowledgeBaseService {

    private final KnowledgeBaseMapper kbMapper;
    private final JdbcTemplate jdbc;
    private final StorageService storageService;
    private final com.example.ragagent.manage.admin.chunk.VectorSyncService vectorSyncService;
    private final com.example.ragagent.manage.admin.table.TableIngestHook tableIngestHook;

    public KnowledgeBaseService(KnowledgeBaseMapper kbMapper, JdbcTemplate jdbc,
                                StorageService storageService,
                                com.example.ragagent.manage.admin.chunk.VectorSyncService vectorSyncService,
                                com.example.ragagent.manage.admin.table.TableIngestHook tableIngestHook) {
        this.vectorSyncService = vectorSyncService;
        this.tableIngestHook = tableIngestHook;
        this.kbMapper = kbMapper;
        this.jdbc = jdbc;
        this.storageService = storageService;
    }

    public List<KbView> list(boolean isAdmin, String search) {
        // 可见范围统一走 KbVisibilityPolicy（M5-T2：规则只此一处）
        KbVisibilityPolicy.Scope scope = KbVisibilityPolicy.scopeFor(isAdmin);
        List<KnowledgeBase> rows;
        if (scope.admin()) {
            LambdaQueryWrapper<KnowledgeBase> qw = new LambdaQueryWrapper<>();
            if (search != null && !search.isBlank()) {
                qw.like(KnowledgeBase::getName, search.trim());
            }
            qw.orderByDesc(KnowledgeBase::getCreatedAt);
            rows = kbMapper.selectList(qw);
        } else {
            if (scope.uid() == null) {
                return List.of();
            }
            List<Object> args = new ArrayList<>(KbVisibilityPolicy.visibleKbIdsArgs(scope));
            StringBuilder sql = new StringBuilder("SELECT kb.* FROM knowledge_base kb WHERE kb.id IN (")
                    .append(KbVisibilityPolicy.visibleKbIdsSql(scope)).append(") ");
            if (search != null && !search.isBlank()) {
                sql.append("AND kb.name LIKE ? ");
                args.add("%" + search.trim() + "%");
            }
            sql.append("ORDER BY kb.created_at DESC");
            rows = jdbc.query(sql.toString(), (rs, n) -> mapRow(rs), args.toArray());
        }
        // 批量统计文档数/分段数（M2 起为真实值；两条 GROUP BY 避免 N+1）
        Map<Long, Integer> docCounts = countByKb("SELECT kb_id, COUNT(*) FROM document GROUP BY kb_id");
        Map<Long, Integer> chunkCounts = new HashMap<>();
        jdbc.query("SELECT d.kb_id, COUNT(c.id) FROM document d "
                        + "LEFT JOIN document_chunk c ON c.doc_id = d.id GROUP BY d.kb_id",
                rs -> {
                    chunkCounts.put(rs.getLong(1), rs.getInt(2));
                });
        return rows.stream()
                .map(kb -> KbView.from(kb,
                        docCounts.getOrDefault(kb.getId(), 0),
                        chunkCounts.getOrDefault(kb.getId(), 0)))
                .toList();
    }

    /**
     * 知识库服务端分页（T3 口径 4：MP PaginationInnerInterceptor + 物理 LIMIT）。
     *
     * <p>保留上方 {@link #list(boolean, String)} 全量接口不变（ChatView 下拉仍在使用），
     * 本方法仅供 {@code GET /api/knowledge-bases/page} 使用。权限过滤与全量列表同源：
     * 管理员看全部；普通用户经 kb_authorization 子查询只看被授权库。</p>
     *
     * <p>total/size/current 出参用 {@link KbPage} 的 int 字段，规避全局 Long→String
     * 序列化导致的分页器异常（M2-007/008）。</p>
     */
    public KbPage page(boolean isAdmin, String search, int page, int size) {
        int current = Math.max(page, 1);
        int pageSize = Math.min(Math.max(size, 1), 100);

        LambdaQueryWrapper<KnowledgeBase> qw = new LambdaQueryWrapper<>();
        if (search != null && !search.isBlank()) {
            qw.like(KnowledgeBase::getName, search.trim());
        }
        KbVisibilityPolicy.Scope scope = KbVisibilityPolicy.scopeFor(isAdmin);
        if (!scope.admin()) {
            if (scope.uid() == null) {
                return new KbPage(0, pageSize, current, List.of());
            }
            KbVisibilityPolicy.applyTo(qw, scope);
        }
        // created_at 为秒级：同秒建库时追加唯一键 id 兜底，保证分页排序稳定（AC4）
        qw.orderByDesc(KnowledgeBase::getCreatedAt).orderByDesc(KnowledgeBase::getId);

        Page<KnowledgeBase> mpPage = new Page<>(current, pageSize);
        kbMapper.selectPage(mpPage, qw);
        int total = (int) Math.min(mpPage.getTotal(), Integer.MAX_VALUE);
        List<KnowledgeBase> rows = mpPage.getRecords();
        if (rows.isEmpty()) {
            return new KbPage(total, pageSize, current, List.of());
        }

        // 仅统计当前页数据，避免全表 GROUP BY（与全量列表的计数口径一致）
        List<Long> ids = rows.stream().map(KnowledgeBase::getId).toList();
        String placeholders = placeholders(ids.size());
        Map<Long, Integer> docCounts = countByKbIds(
                "SELECT kb_id, COUNT(*) FROM document WHERE kb_id IN (" + placeholders
                        + ") GROUP BY kb_id", ids);
        Map<Long, Integer> chunkCounts = countByKbIds(
                "SELECT d.kb_id, COUNT(c.id) FROM document d "
                        + "LEFT JOIN document_chunk c ON c.doc_id = d.id "
                        + "WHERE d.kb_id IN (" + placeholders + ") GROUP BY d.kb_id", ids);
        List<KbView> records = rows.stream()
                .map(kb -> KbView.from(kb,
                        docCounts.getOrDefault(kb.getId(), 0),
                        chunkCounts.getOrDefault(kb.getId(), 0)))
                .toList();
        return new KbPage(total, pageSize, current, records);
    }

    private String placeholders(int n) {
        StringBuilder sb = new StringBuilder(n * 2);
        for (int i = 0; i < n; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append('?');
        }
        return sb.toString();
    }

    private Map<Long, Integer> countByKbIds(String sql, List<Long> ids) {
        Map<Long, Integer> out = new HashMap<>();
        jdbc.query(sql, rs -> {
            out.put(rs.getLong(1), rs.getInt(2));
        }, ids.toArray());
        return out;
    }

    /**
     * 库详情（M2-001）：文档页/上传弹窗读取库默认策略与名称。
     *
     * <p>权限语义与文档接口一致（不泄露库存在性以外的信息）：
     * 管理员短路；普通用户先查授权——未授权一律 403"无权限"（无论库是否存在），
     * 已授权才做存在性校验（404）。</p>
     */
    public KbView detail(Long id) {
        if (!isAdmin()) {
            Long uid = currentUid();
            Integer granted = jdbc.queryForObject(
                    "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                    Integer.class, id, uid);
            if (granted == null || granted == 0) {
                throw new BizException(403, "无权限");
            }
        }
        KnowledgeBase kb = require(id);
        int docs = countOne("SELECT COUNT(*) FROM document WHERE kb_id = ?", id);
        int chunks = countOne(
                "SELECT COUNT(*) FROM document_chunk c JOIN document d ON d.id = c.doc_id WHERE d.kb_id = ?", id);
        return KbView.from(kb, docs, chunks);
    }

    public KbView create(KbUpsertRequest request) {
        validate(request);
        Long count = kbMapper.selectCount(new LambdaQueryWrapper<KnowledgeBase>()
                .eq(KnowledgeBase::getName, request.name().trim()));
        if (count != null && count > 0) {
            throw new BizException(409, "知识库名称已存在");
        }
        KnowledgeBase kb = new KnowledgeBase();
        kb.setName(request.name().trim());
        kb.setDescription(request.description());
        applyDefaultStrategy(kb, request);
        kb.setCreatedBy(currentUid());
        kbMapper.insert(kb);
        return KbView.from(kb);
    }

    public KbView update(Long id, KbUpsertRequest request) {
        validate(request);
        KnowledgeBase kb = require(id);
        String newName = request.name().trim();
        Long count = kbMapper.selectCount(new LambdaQueryWrapper<KnowledgeBase>()
                .eq(KnowledgeBase::getName, newName)
                .ne(KnowledgeBase::getId, id));
        if (count != null && count > 0) {
            throw new BizException(409, "知识库名称已存在");
        }
        kb.setName(newName);
        kb.setDescription(request.description());
        applyDefaultStrategy(kb, request);
        kbMapper.updateById(kb);
        // 带回真实计数（编辑响应与列表口径一致）
        int docs = countOne("SELECT COUNT(*) FROM document WHERE kb_id = ?", id);
        int chunks = countOne(
                "SELECT COUNT(*) FROM document_chunk c JOIN document d ON d.id = c.doc_id WHERE d.kb_id = ?", id);
        return KbView.from(kb, docs, chunks);
    }

    /**
     * 删除知识库：级联清除授权 + 文档 + 分段 + 存储对象（功能设计 4.1
     * "将同时删除其下全部文档与分段"）。解析中的文档不拦截——库删除是用户
     * 明确的最高优先级意图，异步任务发现文档不存在会自行丢弃（ParseTaskService 守卫）。
     */
    @Transactional
    public void delete(Long id) {
        require(id);
        // 先取全部 objectKey（删记录后就查不到了）
        List<String> objectKeys = jdbc.queryForList(
                "SELECT stored_path FROM document WHERE kb_id = ?", String.class, id);

        jdbc.update("DELETE FROM document_chunk WHERE doc_id IN "
                + "(SELECT id FROM document WHERE kb_id = ?)", id);
        jdbc.update("DELETE FROM document WHERE kb_id = ?", id);
        jdbc.update("DELETE FROM kb_authorization WHERE kb_id = ?", id);
        // 安全审查修复：问答配置表（V4 kb_qa_config）同事务级联删除——
        // 否则删库后遗留孤儿配置行（kb_qa_config 无外键，DB 不会自动级联）
        jdbc.update("DELETE FROM kb_qa_config WHERE kb_id = ?", id);
        kbMapper.deleteById(id);

        // M3：级联删知识库向量（按 kb_id 过滤；失败仅记日志，残留由召回 DB 联查兜底）
        // 注意：VectorSyncService 内部已登记"事务提交后才执行"（见 afterCommit 注释）
        vectorSyncService.removeKb(id);
        // A7：表卡片按 kb_id 在 afterCommit 删除；失败只 warning，不影响删除
        tableIngestHook.afterKbDeleted(id);

        // 存储对象删除放事务末尾尽力而为：失败仅孤儿文件（可人工清理），不回滚库删除
        for (String key : objectKeys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            try {
                storageService.delete(key);
            } catch (Exception ignored) {
                // 见上：不阻断
            }
        }
    }

    private void validate(KbUpsertRequest request) {
        if (request.name() == null || request.name().isBlank()) {
            throw new BizException(400, "知识库名称不能为空");
        }
        if (request.name().trim().length() > 50) {
            throw new BizException(400, "名称最长50字符");
        }
        if (request.description() != null && request.description().length() > 500) {
            throw new BizException(400, "描述最长500字符");
        }
        // 策略参数越界 → 400 携带范围文案（复用 SplitParams 断言，与上传接口同源）
        request.resolvedParams();
    }

    /** 写入库级默认策略（策略名规范化 + 参数断言已在 validate 完成）。 */
    private void applyDefaultStrategy(KnowledgeBase kb, KbUpsertRequest request) {
        kb.setDefaultStrategy(request.resolvedStrategy());
        var p = request.resolvedParams();
        kb.setDefaultTargetLength(p.targetLength());
        kb.setDefaultOverlap(p.overlap());
        kb.setDefaultHeadingLevel(p.headingLevel());
    }

    private Map<Long, Integer> countByKb(String sql) {
        Map<Long, Integer> out = new HashMap<>();
        jdbc.query(sql, rs -> {
            out.put(rs.getLong(1), rs.getInt(2));
        });
        return out;
    }

    private int countOne(String sql, Long id) {
        Integer n = jdbc.queryForObject(sql, Integer.class, id);
        return n == null ? 0 : n;
    }

    private KnowledgeBase require(Long id) {
        KnowledgeBase kb = kbMapper.selectById(id);
        if (kb == null) {
            throw new BizException(404, "知识库不存在");
        }
        return kb;
    }

    private KnowledgeBase mapRow(java.sql.ResultSet rs) throws java.sql.SQLException {
        KnowledgeBase kb = new KnowledgeBase();
        kb.setId(rs.getLong("id"));
        kb.setName(rs.getString("name"));
        kb.setDescription(rs.getString("description"));
        kb.setCreatedBy(rs.getLong("created_by"));
        // M2 新列：老数据可能为 NULL，读取时兜底
        kb.setDefaultStrategy(rs.getString("default_strategy"));
        kb.setDefaultTargetLength((Integer) rs.getObject("default_target_length"));
        kb.setDefaultOverlap((Integer) rs.getObject("default_overlap"));
        kb.setDefaultHeadingLevel((Integer) rs.getObject("default_heading_level"));
        java.sql.Timestamp createdAt = rs.getTimestamp("created_at");
        if (createdAt != null) {
            kb.setCreatedAt(createdAt.toLocalDateTime());
        }
        return kb;
    }

    private Long currentUid() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }

    /** 当前会话是否管理员（JwtAuthFilter 注入 ROLE_* 权限，与其它 Service 判定口径一致）。 */
    private boolean isAdmin() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}

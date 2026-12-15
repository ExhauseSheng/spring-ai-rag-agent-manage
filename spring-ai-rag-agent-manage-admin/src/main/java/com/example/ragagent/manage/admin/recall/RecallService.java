package com.example.ragagent.manage.admin.recall;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;

import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.QaConfigService;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

/**
 * 召回测试（排期 M3 #2 核心；功能设计 4.4）。
 *
 * <p>链路：权限校验 → 按库过滤（kb_id 元数据）+ 临时 TopN/阈值检索 Milvus
 * → DB 联查兜底 → 排名/分数/来源/内容出参。</p>
 *
 * <p><b>DB 联查的三重作用</b>：
 * ① 展示以库内为权威——即使向量删除失败残留旧文，展示也不会错位；
 * ② 过滤已删分段/文档（向量删除失败的兜底防线，验收"删除后立即召回不到"的最终保证）；
 * ③ 取 filename/seq 等展示字段（向量元数据只存 id 类信息）。</p>
 *
 * <p>临时参数（topN/threshold）仅当次生效、不写库；缺省回落库问答配置
 * （阶段 4 接入前用内置默认 5 / 0.50）。权限与文档列表同语义：
 * 管理员短路，普通用户必须有该库授权（否则 403 不泄露库信息）。</p>
 */
@Service
public class RecallService {

    private static final Logger log = LoggerFactory.getLogger(RecallService.class);

    private static final int MAX_TOP_N = 20;

    private final VectorStore vectorStore;
    private final JdbcTemplate jdbc;
    private final KnowledgeBaseMapper kbMapper;
    private final QaConfigService qaConfigService;

    public RecallService(VectorStore vectorStore, JdbcTemplate jdbc, KnowledgeBaseMapper kbMapper,
                         QaConfigService qaConfigService) {
        this.vectorStore = vectorStore;
        this.jdbc = jdbc;
        this.kbMapper = kbMapper;
        this.qaConfigService = qaConfigService;
    }

    /**
     * 执行一次召回测试。
     *
     * @param topN      null → 回落该库问答配置的 TopN（功能设计 4.4："默认读取该库问答配置"）
     * @param threshold null → 回落该库问答配置的阈值
     */
    public RecallResult recall(Long kbId, String question, Integer topN, Double threshold) {
        requireVisible(kbId);
        if (question == null || question.isBlank()) {
            throw new BizException(400, "请输入问题");
        }
        QaConfigService.Effective cfg = qaConfigService.effective(kbId);
        int effectiveTopN = topN != null ? topN : cfg.topN();
        double effectiveThreshold = threshold != null ? threshold : cfg.threshold();
        // 临时参数越界拒绝（与问答配置同源口径，curl 直调同样被拒）
        if (effectiveTopN < 1 || effectiveTopN > MAX_TOP_N) {
            throw new BizException(400, "TopN 需在 1~" + MAX_TOP_N + " 之间");
        }
        if (effectiveThreshold < 0 || effectiveThreshold > 1) {
            throw new BizException(400, "相似度阈值需在 0~1 之间");
        }

        // ① 向量检索（query 侧同样走 Ollama embedding；停机时友好 503 而非白屏/堆栈）
        List<Document> raw;
        try {
            raw = vectorStore.similaritySearch(
                    VectorSyncService.searchRequest(question.strip(), effectiveTopN, effectiveThreshold, kbId));
        } catch (Exception e) {
            log.error("召回检索失败 kbId={} reason={}", kbId, e.getMessage());
            throw new BizException(503, "召回服务不可用（向量模型未就绪），请稍后重试");
        }
        if (raw == null || raw.isEmpty()) {
            return new RecallResult(effectiveTopN, effectiveThreshold, List.of());
        }

        // ② DB 联查：权威展示数据 + 过滤已删分段残留（向量删除失败的兜底防线）
        List<Long> hitIds = new ArrayList<>();
        for (Document d : raw) {
            try {
                hitIds.add(Long.valueOf(d.getId()));
            } catch (NumberFormatException ignored) {
                // 非本系统写入的向量 id（如历史实验集合混入）直接跳过
            }
        }
        if (hitIds.isEmpty()) {
            return new RecallResult(effectiveTopN, effectiveThreshold, List.of());
        }
        Map<Long, Map<String, Object>> rowsById = loadChunkRows(kbId, hitIds);

        // ③ 按检索分数降序重排（过滤已删段后 rank 连续无空洞）；双重阈值防线
        List<RecallResult.Hit> hits = new ArrayList<>();
        int rank = 1;
        for (Document d : raw) {
            double score = d.getScore() == null ? 0.0 : d.getScore();
            if (score < effectiveThreshold) {
                continue; // 兜底：即便存储层未应用阈值，此处也按阈值过滤
            }
            Map<String, Object> row;
            try {
                row = rowsById.get(Long.valueOf(d.getId()));
            } catch (NumberFormatException e) {
                continue;
            }
            if (row == null) {
                continue; // 分段已删（向量残留）→ 不展示
            }
            hits.add(new RecallResult.Hit(
                    rank++,
                    score,
                    ((Number) row.get("doc_id")).longValue(),
                    (String) row.get("filename"),
                    ((Number) row.get("seq")).intValue(),
                    ((Number) row.get("id")).longValue(),
                    (String) row.get("content")));
        }
        log.info("召回测试 kbId={} queryTopN={} threshold={} rawHits={} validHits={}",
                kbId, effectiveTopN, effectiveThreshold, raw.size(), hits.size());
        return new RecallResult(effectiveTopN, effectiveThreshold, hits);
    }

    /** 批量取分段及其文档文件名（限定 kb_id：向量层已过滤，此处双保险防越库泄露）。 */
    private Map<Long, Map<String, Object>> loadChunkRows(Long kbId, List<Long> ids) {
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < ids.size(); i++) {
            ph.append(i == 0 ? "?" : ",?");
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT c.id, c.doc_id, c.seq, c.content, d.filename "
                        + "FROM document_chunk c JOIN document d ON d.id = c.doc_id "
                        + "WHERE d.kb_id = ? AND c.id IN (" + ph + ")",
                appendKbId(ids, kbId));
        Map<Long, Map<String, Object>> out = new HashMap<>();
        for (Map<String, Object> r : rows) {
            out.put(((Number) r.get("id")).longValue(), r);
        }
        return out;
    }

    private Object[] appendKbId(List<Long> ids, Long kbId) {
        Object[] args = new Object[ids.size() + 1];
        args[0] = kbId;
        for (int i = 0; i < ids.size(); i++) {
            args[i + 1] = ids.get(i);
        }
        return args;
    }

    /** 可见性（与 DocumentService.requireVisible 同语义：管理员短路，否则查授权）。 */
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
}

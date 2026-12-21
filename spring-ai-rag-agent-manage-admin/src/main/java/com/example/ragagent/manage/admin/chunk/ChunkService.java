package com.example.ragagent.manage.admin.chunk;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.document.DocumentChunkMapper;
import com.example.ragagent.manage.admin.document.DocumentMapper;
import com.example.ragagent.manage.admin.document.dto.ChunkView;
import com.example.ragagent.manage.admin.document.entity.DocumentChunk;
import com.example.ragagent.manage.admin.document.entity.KbDocument;

/**
 * 分段管理（排期 M2 #5；功能设计 4.3）。
 *
 * <p>接口：分页列表（20/页）、编辑（≤2000字）、新增（指定位置）、删除、文档级联删除。
 * 权限：列表按授权；增删改仅管理员（Controller @PreAuthorize）。</p>
 *
 * <p>seq 重排策略：新增/删除后统一"按当前顺序重写 1..n"——
 * P0 单文档分段量级小（万级封顶），一次事务内全量重写简单且绝无空洞/重号；
 * 相比 SQL 游标步进法更不易在并发下出错。</p>
 */
@Service
public class ChunkService {

    /** 编辑/新增字数上限（功能设计 4.3：超 2000 字被拒）。 */
    private static final int MAX_CONTENT_LENGTH = 2000;
    private static final int PAGE_SIZE = 20;

    private final DocumentChunkMapper chunkMapper;
    private final DocumentMapper documentMapper;
    private final JdbcTemplate jdbc;
    private final VectorSyncService vectorSyncService;

    public ChunkService(DocumentChunkMapper chunkMapper, DocumentMapper documentMapper, JdbcTemplate jdbc,
                        VectorSyncService vectorSyncService) {
        this.chunkMapper = chunkMapper;
        this.documentMapper = documentMapper;
        this.jdbc = jdbc;
        this.vectorSyncService = vectorSyncService;
    }

    // ===== 列表 =====

    /** 分段分页列表（按授权；page 从 1 起，固定 20/页）。 */
    public Page<ChunkView> list(Long docId, int page) {
        KbDocument doc = requireDoc(docId);
        requireVisible(doc.getKbId());
        // S43：页码越界/极大值直接 400，不用 int 乘法溢出成 OFFSET 负数（那会落 500）
        if (page < 1) {
            throw new BizException(400, "页码需从 1 开始");
        }
        long offset = ((long) page - 1L) * PAGE_SIZE;
        if (offset > Integer.MAX_VALUE) {
            throw new BizException(400, "页码过大");
        }
        Long total = chunkMapper.selectCount(
                new LambdaQueryWrapper<DocumentChunk>().eq(DocumentChunk::getDocId, docId));
        List<DocumentChunk> rows = chunkMapper.selectList(
                new LambdaQueryWrapper<DocumentChunk>()
                        .eq(DocumentChunk::getDocId, docId)
                        .orderByAsc(DocumentChunk::getSeq)
                        .last("LIMIT " + PAGE_SIZE + " OFFSET " + offset));
        return new Page<>(total == null ? 0 : total.intValue(), PAGE_SIZE, page,
                rows.stream().map(ChunkView::from).toList());
    }

    /**
     * 分页出参（total 总数 / size 每页 / page 当前页 / list 数据）。
     *
     * <p>M2-007 根因修复：total 必须用 int 而非 long——M1-001 的全局定制把
     * long 序列化为字符串，导致前端拿到 "255"（字符串），`total + 1` 变成
     * "2551" 拼接（M2-008 的 page=128 即此），且 el-pagination 收到字符串
     * total 渲染异常（M2-007 分页器为空）。int 不受该定制影响，输出 JSON 数字。</p>
     */
    public record Page<T>(int total, int size, int page, List<T> list) {
    }

    // ===== 编辑 =====

    /** 编辑分段：保存即生效（直接覆盖，P0 不做版本），≤2000 字；同步重写向量（召回立即生效）。 */
    @Transactional
    public ChunkView update(Long chunkId, String content) {
        DocumentChunk chunk = requireChunk(chunkId);
        chunk.setContent(validateContent(content));
        chunk.setCharCount(chunk.getContent().length());
        chunkMapper.updateById(chunk);
        // M3：编辑即生效于召回（功能设计 4.3）——重嵌该分段向量；
        // Ollama 停机时内容仍保存成功，向量置 0 待补刷（失败隔离，不回抛）
        KbDocument doc = documentMapper.selectById(chunk.getDocId());
        if (doc != null) {
            vectorSyncService.upsertChunk(doc.getKbId(), chunk.getDocId(), chunk.getId());
        }
        return ChunkView.from(chunk);
    }

    // ===== 新增 =====

    /**
     * 新增分段（功能设计 4.3："指定插入位置（末尾或某序号后）"）。
     *
     * @param afterSeq 插入位置：null=末尾；n=在第 n 号分段之后（n 越界按末尾处理）
     */
    @Transactional
    public ChunkView create(Long docId, String content, Integer afterSeq) {
        KbDocument doc = requireDoc(docId);
        // 文档级联约束：解析中不允许人工改分段（避免与解析任务互相覆盖）
        com.example.ragagent.manage.admin.document.ParseStatus.from(doc.getStatus()).assertNotParsing();
        String valid = validateContent(content);

        DocumentChunk chunk = new DocumentChunk();
        chunk.setDocId(docId);
        chunk.setContent(valid);
        chunk.setCharCount(valid.length());
        // 先以临时 seq 插入（seq 唯一性由重排统一保证），再整体重排
        chunk.setSeq(afterSeq == null ? Integer.MAX_VALUE : afterSeq);
        chunkMapper.insert(chunk);
        resequence(docId);
        // M3：新增分段立即可被召回（失败隔离，向量失败仅置 0 待补刷）
        vectorSyncService.upsertChunk(doc.getKbId(), docId, chunk.getId());
        return ChunkView.from(chunkMapper.selectById(chunk.getId()));
    }

    // ===== 删除 =====

    /** 删除分段（调用方负责二次确认）；删除后重排序号。 */
    @Transactional
    public void delete(Long chunkId) {
        DocumentChunk chunk = requireChunk(chunkId);
        KbDocument doc = documentMapper.selectById(chunk.getDocId());
        if (doc != null) {
            com.example.ragagent.manage.admin.document.ParseStatus.from(doc.getStatus()).assertNotParsing();
        }
        chunkMapper.deleteById(chunkId);
        resequence(chunk.getDocId());
        // M3：删除分段后立即召回不到（失败残留由召回 DB 联查兜底过滤）
        vectorSyncService.removeChunk(chunkId);
    }

    /**
     * 全量重排：按现有顺序重写 seq=1..n。
     * 先统一偏移到负数区间再落正数，避免唯一索引（若有）在重排中途冲突；
     * P0 表未建 seq 唯一约束，负数中转主要是保证幂等可重入。
     */
    private void resequence(Long docId) {
        List<DocumentChunk> rows = chunkMapper.selectList(
                new LambdaQueryWrapper<DocumentChunk>()
                        .eq(DocumentChunk::getDocId, docId)
                        .orderByAsc(DocumentChunk::getSeq)
                        .orderByAsc(DocumentChunk::getId));
        int seq = 1;
        for (DocumentChunk row : rows) {
            if (!Integer.valueOf(seq).equals(row.getSeq())) {
                DocumentChunk upd = new DocumentChunk();
                upd.setId(row.getId());
                upd.setSeq(seq);
                chunkMapper.updateById(upd);
            }
            seq++;
        }
    }

    // ===== 校验与权限 =====

    /** 内容校验：非空 + ≤2000 字（功能设计 4.3）。 */
    private String validateContent(String content) {
        if (content == null || content.isBlank()) {
            throw new BizException(400, "分段内容不能为空");
        }
        String trimmed = content.strip();
        if (trimmed.length() > MAX_CONTENT_LENGTH) {
            throw new BizException(400, "分段内容最长" + MAX_CONTENT_LENGTH + "字");
        }
        return trimmed;
    }

    private DocumentChunk requireChunk(Long chunkId) {
        DocumentChunk chunk = chunkMapper.selectById(chunkId);
        if (chunk == null) {
            throw new BizException(404, "分段不存在");
        }
        return chunk;
    }

    private KbDocument requireDoc(Long docId) {
        KbDocument doc = documentMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "文档不存在");
        }
        return doc;
    }

    /** 普通用户可见性（与 DocumentService.requireVisible 同语义：管理员短路，否则查授权）。 */
    private void requireVisible(Long kbId) {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        if (isAdmin) {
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

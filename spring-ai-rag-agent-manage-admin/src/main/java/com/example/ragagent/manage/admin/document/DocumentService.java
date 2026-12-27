package com.example.ragagent.manage.admin.document;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.multipart.MultipartFile;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.example.ragagent.manage.admin.chunk.SplitParams;
import com.example.ragagent.manage.admin.chunk.VectorSyncService;
import com.example.ragagent.manage.admin.common.BizException;
import com.example.ragagent.manage.admin.common.ContentHash;
import com.example.ragagent.manage.admin.document.dto.DocView;
import com.example.ragagent.manage.admin.document.entity.DocumentChunk;
import com.example.ragagent.manage.admin.document.entity.KbDocument;
import com.example.ragagent.manage.admin.document.parse.ParseTaskService;
import com.example.ragagent.manage.admin.knowledge.KnowledgeBaseMapper;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.ocr.OcrDecision;
import com.example.ragagent.manage.admin.ocr.OcrDecisionService;
import com.example.ragagent.manage.admin.ocr.OcrEngineVersion;
import com.example.ragagent.manage.admin.ocr.OcrPageClassifier;
import com.example.ragagent.manage.admin.ocr.OcrProperties;
import com.example.ragagent.manage.admin.ocr.OcrTaskService;
import com.example.ragagent.manage.admin.storage.StorageService;
import com.example.ragagent.manage.admin.user.entity.SysUser;
import com.example.ragagent.manage.admin.user.UserMapper;

/**
 * 文档管理（排期 M2 #1 #4；功能设计 4.2）。
 *
 * <p>权限模型：
 * <ul>
 *   <li>上传/删除/重新解析：仅管理员（Controller @PreAuthorize 兜底，curl 直调也被拒）</li>
 *   <li>列表/下载：管理员短路；普通用户必须对该库有授权（否则 403，不泄露库信息）</li>
 * </ul></p>
 *
 * <p>上传规则（功能设计 4.2）：格式白名单、单文件 ≤50MB、单次 ≤10 个（双端校验：
 * 前端预检 + 此处强制）；同名允许视为新文档；文档记住自己的策略与参数。</p>
 */
@Service
public class DocumentService {

    private static final Logger log = LoggerFactory.getLogger(DocumentService.class);

    /** 支持格式白名单（功能设计 4.2；老格式 .doc/.pptx 走 Tika 兜底提取）。 */
    private static final Set<String> ALLOWED_EXT =
            Set.of("pdf", "docx", "doc", "txt", "md", "xlsx", "pptx",
                    "png", "jpg", "jpeg", "tif", "tiff", "bmp", "webp");

    private static final long MAX_FILE_SIZE = 50L * 1024 * 1024; // 50MB
    private static final int MAX_FILES_PER_UPLOAD = 10;

    private final DocumentMapper documentMapper;
    private final DocumentChunkMapper chunkMapper;
    private final KnowledgeBaseMapper kbMapper;
    private final UserMapper userMapper;
    private final JdbcTemplate jdbc;
    private final StorageService storageService;
    private final ParseTaskService parseTaskService;
    private final VectorSyncService vectorSyncService;
    private final OcrDecisionService ocrDecisionService;
    private final OcrTaskService ocrTaskService;
    private final OcrProperties ocrProperties;
    private final com.example.ragagent.manage.admin.table.TableIngestHook tableIngestHook;

    public DocumentService(DocumentMapper documentMapper, DocumentChunkMapper chunkMapper,
                           KnowledgeBaseMapper kbMapper, UserMapper userMapper, JdbcTemplate jdbc,
                           StorageService storageService, ParseTaskService parseTaskService,
                           VectorSyncService vectorSyncService,
                           OcrDecisionService ocrDecisionService, OcrTaskService ocrTaskService,
                           OcrProperties ocrProperties,
                           com.example.ragagent.manage.admin.table.TableIngestHook tableIngestHook) {
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.kbMapper = kbMapper;
        this.userMapper = userMapper;
        this.jdbc = jdbc;
        this.storageService = storageService;
        this.parseTaskService = parseTaskService;
        this.vectorSyncService = vectorSyncService;
        this.ocrDecisionService = ocrDecisionService;
        this.ocrTaskService = ocrTaskService;
        this.ocrProperties = ocrProperties;
        this.tableIngestHook = tableIngestHook;
    }

    // ===== 上传 =====

    /**
     * 批量上传（一次 ≤10 个）。流程：全量预检 → 逐文件 存储 → 单次落库(PARSING) → 提交异步解析。
     * 预检任一不合格整批拒绝（"上传前拦截"）；存储/入库阶段单文件失败不影响已成功的
     * （失败隔离，技术报告 §3.4）。
     *
     * <p>刻意不加 @Transactional：提交给 @Async 解析任务前记录必须已提交，
     * 否则异步线程读不到未提交行会把任务误判为"文档不存在"而丢弃，
     * 文档永久卡在"解析中"。每条语句自动提交即满足该时序。</p>
     *
     * <p>入库顺序（M2-002）：stored_path 列 NOT NULL 无默认值，必须先存文件拿到
     * objectKey 再 INSERT——预生成雪花 id 供 objectKey 使用，单次插入到位，
     * 杜绝"先插缺列违约、再补更"的两步写。</p>
     *
     * @param strategy 上传弹窗选定策略（null → 用库默认）
     */
    public List<DocView> upload(Long kbId, List<MultipartFile> files,
                                String strategy, Integer targetLength, Integer overlap,
                                Integer headingLevel, String ocrMode) {
        requireKbExists(kbId);
        if (files == null || files.isEmpty()) {
            throw new BizException(400, "请选择要上传的文件");
        }
        if (files.size() > MAX_FILES_PER_UPLOAD) {
            throw new BizException(400, "单次最多上传 " + MAX_FILES_PER_UPLOAD + " 个文件");
        }
        String mode = ocrMode == null || ocrMode.isBlank() ? "auto" : ocrMode.trim().toLowerCase();
        if (!Set.of("auto", "force", "off").contains(mode)) {
            throw new BizException(400, "ocrMode 仅支持 auto / force / off");
        }
        boolean force = "force".equals(mode);
        boolean off = "off".equals(mode);

        // 策略参数：弹窗未带 → 回落库默认（库默认也经 SplitParams 断言，双保险）
        KnowledgeBase kb = kbMapper.selectById(kbId);
        SplitParams params = resolveParams(kb, strategy, targetLength, overlap, headingLevel);

        // 预检全部文件：任一不合格整批拒绝（"上传前拦截"语义）
        for (MultipartFile file : files) {
            if (file == null) {
                throw new BizException(400, "文件参数无效");
            }
            String fname = file.getOriginalFilename() == null ? "未命名" : file.getOriginalFilename();
            String fext = extensionOf(fname);
            if (!ALLOWED_EXT.contains(fext)) {
                throw new BizException(400, "不支持的格式 ." + fext + "（支持：" + String.join(" ", ALLOWED_EXT) + "）");
            }
            if (file.getSize() > MAX_FILE_SIZE) {
                throw new BizException(400, "文件超过 50MB：" + fname);
            }
        }

        List<DocView> created = new ArrayList<>();
        Long uid = currentUid();
        for (MultipartFile file : files) {
            String filename = file.getOriginalFilename() == null ? "未命名" : file.getOriginalFilename();
            String ext = extensionOf(filename);
            byte[] bytes;
            try {
                bytes = file.getBytes();
            } catch (IOException e) {
                throw new BizException(500, "读取文件失败：" + filename);
            }
            // S39：原始字节 SHA-256 + 同库去重（NULL 老文档不参与）
            String hash = ContentHash.sha256(bytes);
            List<Long> duplicates = jdbc.query(
                    "SELECT id FROM document WHERE kb_id=? AND content_hash IS NOT NULL "
                            + "AND content_hash=? AND status IN ('PARSING','SUCCESS') LIMIT 1",
                    (rs, rowNum) -> rs.getLong(1), kbId, hash);
            if (!duplicates.isEmpty()) {
                throw new BizException(409, "该文件已存在（文档 ID " + duplicates.get(0) + "）：" + filename);
            }

            long newDocId = IdWorker.getId();
            OcrDecision decision = ocrDecisionService.decide(ext, bytes, mode);
            log.info("event=ocr_decision docId={} file={} ext={} mode={} needOcr={} {} reason={} policy={}",
                    newDocId, filename, ext, mode, decision.needOcr(), decision.logFields(),
                    decision.reason(), OcrDecisionService.POLICY);
            if (decision.needOcr() && off) {
                // §13 第 4 条：噪声页（文本层不可信）与纯扫描页要能区分，否则用户不知道该改识别模式
                List<Integer> noisyPages = decision.pageQuality().entrySet().stream()
                        .filter(e -> e.getValue() == OcrPageClassifier.PageQuality.NOISY_TEXT)
                        .map(Map.Entry::getKey).sorted().toList();
                throw new BizException(400, (noisyPages.isEmpty() ? ""
                        : "第 " + String.join("、", noisyPages.stream().map(String::valueOf).toList())
                                + " 页文本层不可信（疑似乱码），建议改用自动/强制识别；")
                        + "未检测到可提取文本（扫描件/图片）；已关闭 OCR，请改用自动或强制识别："
                        + filename);
            }
            if (decision.needOcr() && !ocrProperties.isEnabled()) {
                throw new BizException(400, "OCR 未启用，暂不支持扫描件/图片上传：" + filename);
            }

            KbDocument doc = new KbDocument();
            doc.setId(newDocId);
            doc.setKbId(kbId);
            doc.setFilename(filename);
            doc.setExt(ext);
            doc.setSizeBytes(file.getSize());
            doc.setStatus(ParseStatus.PARSING.name());
            doc.setContentHash(hash);
            doc.setSplitStrategy(params0orName(strategy, kb));
            doc.setSplitTargetLength(params.targetLength());
            doc.setSplitOverlap(params.overlap());
            doc.setSplitHeadingLevel(params.headingLevel());
            doc.setUploadedBy(uid);

            try (InputStream in = new ByteArrayInputStream(bytes)) {
                doc.setStoredPath(storageService.store(
                        String.valueOf(kbId), String.valueOf(doc.getId()), filename, in, file.getSize()));
            } catch (IOException e) {
                throw new BizException(500, "文件存储失败：" + filename);
            }
            try {
                documentMapper.insert(doc);
            } catch (DataAccessException e) {
                deleteStoredQuietly(doc.getStoredPath());
                log.error("文档记录入库失败 filename={}", filename, e);
                throw new BizException(500, "文档记录保存失败：" + filename);
            }

            if (decision.needOcr()) {
                try {
                    boolean queued = ocrTaskService.enqueue(doc.getId(), force);
                    if (!queued) {
                        rollbackUpload(doc, "OCR 任务入队失败");
                        throw new BizException(500, "OCR 任务入队失败：" + filename);
                    }
                    doc.setOcrStatus("PENDING");
                    doc.setOcrEngine(OcrEngineVersion.forMode(ocrProperties.getMode()));
                } catch (OcrTaskService.ProgressRefreshException e) {
                    // A4 §6 第 4 条：内部错误不能伪装成「状态不允许」；回滚这条文档再按 5xx 报
                    rollbackUpload(doc, "OCR 进度重派生失败");
                    throw new BizException(500, "识别进度更新失败，请稍后重试：" + filename);
                } catch (org.springframework.core.task.TaskRejectedException e) {
                    // 队列满：删行 + 删对象，同批已完成文件不回收
                    rollbackUpload(doc, "OCR 队列已满");
                    throw new BizException(429, "识别队列已满，请稍后重试：" + filename);
                } catch (OcrTaskService.EnqueueTransactionException e) {
                    // A4 深审 P2：内部错误（事务已回滚 / 唤醒任务失败）按 5xx 报，不能说成「状态不允许」
                    rollbackUpload(doc, "OCR 任务提交失败");
                    throw new BizException(500, "识别任务提交失败，请稍后重试：" + filename);
                }
            } else {
                parseTaskService.submit(doc.getId());
            }
            created.add(DocView.from(doc, 0, currentUsername()));
        }
        return created;
    }

    /** 429/入队失败：删除刚插入的行与已存对象；删除对象失败只留孤儿文件，不留半截行。 */
    private void rollbackUpload(KbDocument doc, String reason) {
        try {
            documentMapper.deleteById(doc.getId());
        } catch (Exception e) {
            // 删行失败兜底：明确置 FAILED，绝不留一条永不前进的 PARSING 半截行
            log.warn("上传回滚删除 document 行失败 docId={} reason={}", doc.getId(), e.getMessage());
            try {
                jdbc.update("UPDATE document SET status='FAILED', ocr_status='FAILED', "
                        + "ocr_fail_reason=?, fail_reason=?, updated_at=NOW() WHERE id=?",
                        reason, reason, doc.getId());
            } catch (Exception updateError) {
                log.error("上传回滚兜底置 FAILED 失败 docId={} reason={}",
                        doc.getId(), updateError.getMessage());
            }
        }
        deleteStoredQuietly(doc.getStoredPath());
    }

    private void deleteStoredQuietly(String storedPath) {
        if (storedPath == null) {
            return;
        }
        try {
            storageService.delete(storedPath);
        } catch (IOException ignored) {
            log.warn("上传回滚清理存储对象失败 path={}（遗留孤儿文件）", storedPath);
        }
    }

    // ===== 列表 =====

    /** 文档列表（按授权）。带分段数与上传人名（功能设计 4.2 列）。 */
    public List<DocView> list(Long kbId) {
        requireVisible(kbId);
        List<KbDocument> docs = documentMapper.selectList(
                new LambdaQueryWrapper<KbDocument>()
                        .eq(KbDocument::getKbId, kbId)
                        .orderByDesc(KbDocument::getCreatedAt));
        if (docs.isEmpty()) {
            return List.of();
        }
        // 批量取分段数与上传人名（避免 N+1）
        List<Long> docIds = docs.stream().map(KbDocument::getId).toList();
        var counts = countChunks(docIds);
        var names = userNameMap(docs.stream().map(KbDocument::getUploadedBy).distinct().toList());
        List<DocView> out = new ArrayList<>(docs.size());
        for (KbDocument d : docs) {
            out.add(DocView.from(d, counts.getOrDefault(d.getId(), 0),
                    names.get(d.getUploadedBy())));
        }
        return out;
    }

    /** 文档详情（分段页头部需要文件名/状态）。 */
    public DocView detail(Long docId) {
        KbDocument doc = requireDoc(docId);
        requireVisible(doc.getKbId());
        var counts = countChunks(List.of(docId));
        var names = userNameMap(List.of(doc.getUploadedBy()));
        return DocView.from(doc, counts.getOrDefault(docId, 0), names.get(doc.getUploadedBy()));
    }

    // ===== 重新解析 =====

    /** 重新解析：沿用文档自身策略（不读库默认），状态回 PARSING，旧分段由解析任务成功后替换。 */
    public DocView reparse(Long docId) {
        KbDocument doc = requireDoc(docId);
        // 状态机守卫：解析中禁止重入（409 任务进行中）
        ParseStatus.from(doc.getStatus()).assertNotParsing();
        doc.setStatus(ParseStatus.PARSING.name());
        doc.setFailReason(null);
        documentMapper.updateById(doc);
        parseTaskService.submit(docId);
        return detail(docId);
    }

    // ===== OCR 手动重识别 =====

    /** force 重识别：同引擎也允许真重跑；SUCCESS/FAILED 均可（P1.2-S39）。 */
    public DocView retryOcr(Long docId) {
        KbDocument doc = requireDoc(docId);
        if (!ocrProperties.isEnabled()) {
            throw new BizException(400, "OCR 未启用");
        }
        boolean ocrCapable = OcrDecisionService.isImage(doc.getExt())
                || "pdf".equalsIgnoreCase(doc.getExt()) || doc.getOcrStatus() != null;
        if (!ocrCapable) {
            throw new BizException(400, "该文档类型不支持 OCR：" + doc.getExt());
        }
        try {
            ocrTaskService.retry(docId);
        } catch (org.springframework.core.task.TaskRejectedException e) {
            throw new BizException(429, "识别队列已满，请稍后重试");
        } catch (OcrTaskService.ProgressRefreshException e) {
            // A4 §6 第 4 条：区别于「状态不允许」409 —— 这是服务内部错误（已回滚、可重试）
            throw new BizException(500, "识别进度更新失败，请稍后重试");
        } catch (OcrTaskService.EnqueueTransactionException e) {
            // A4 深审 P2：数据库/唤醒任务故障同样不许伪装成 409「状态不允许」
            throw new BizException(500, "识别任务提交失败，请稍后重试");
        } catch (IllegalStateException e) {
            throw new BizException(409, e.getMessage());
        }
        return detail(docId);
    }

    // ===== 删除 =====

    /**
     * 删除文档：解析中禁止（409）；级联删分段 + 存储对象（功能设计 4.2）。
     *
     * <p>M2-005 修复：将"读状态→断言→删除"的两步检查改为**单语句原子条件删除**
     * （DELETE ... WHERE status &lt;&gt; 'PARSING'），彻底关闭检查-删除窗口——
     * 并发重解析把状态改回 PARSING 的 TOCTOU 也不再可能绕过防线；
     * rows=0 结合前置存在性检查即可断定"解析中"，抛 409。</p>
     *
     * <p>同时记录删除时观察到的状态：若第五轮复测再现"200"，
     * 日志将给出删除时刻的真实状态（SUCCESS/FAILED=解析先完成、删除合法；
     * PARSING=需继续深挖），消除观测歧义。</p>
     */
    @Transactional
    public void delete(Long docId) {
        KbDocument doc = requireDoc(docId); // 404 前置（同时取 storedPath 供清理）
        // 原子条件删除：仅终态可删，决策只看本语句影响行数（M2-005）。
        // 注意：日志必须在语句之后——控制台 I/O 可达数十毫秒，若夹在"读状态→删除"
        // 之间会把状态翻转窗口放大到毫秒级（第五轮复测"观察 PARSING 却删除成功"即
        // 因解析恰在该窗口内完成：读时 PARSING、语句执行时已 SUCCESS，删除合法）
        int rows = jdbc.update("DELETE FROM document WHERE id = ? AND status <> 'PARSING'", docId);
        log.info("删除文档 docId={} requireDoc时状态={} 条件删除行数={}（行数1=语句执行时已是终态，删除合法；行数0=解析中已拦）",
                docId, doc.getStatus(), rows);
        if (rows == 0) {
            // 语句执行时刻状态为 PARSING（原子判定）→ 未删掉只可能是解析中
            throw new BizException(409, "任务进行中，请稍后再试");
        }
        // 文档行已删（同事务），级联删分段；存储对象删除放最后尽力而为（失败只记不阻断，避免孤儿记录不可再删）
        chunkMapper.delete(new LambdaQueryWrapper<DocumentChunk>().eq(DocumentChunk::getDocId, docId));
        // M3：删除文档后立即召回不到——按 doc_id 过滤删向量（失败仅记日志，
        // 残留向量由召回侧 DB 联查兜底过滤，不会展示已删内容）
        vectorSyncService.removeDoc(docId);
        // A7：表卡片按 afterCommit 删除（DB 回滚则卡不删）；失败只 warning，不影响删除
        tableIngestHook.afterDocumentDeleted(docId);
        if (doc.getStoredPath() != null && !doc.getStoredPath().isBlank()) {
            try {
                storageService.delete(doc.getStoredPath());
            } catch (IOException ignored) {
                // 孤儿文件可后续人工清理；库内记录已删，业务不受影响
            }
        }
    }

    // ===== 下载 =====

    /** 后端代理流式下载（先鉴权再转发，保证库级权限不绕过——技术报告 §3.3）。 */
    public void download(Long docId, OutputStream out) throws IOException {
        KbDocument doc = requireDoc(docId);
        requireVisible(doc.getKbId());
        try (InputStream in = storageService.load(doc.getStoredPath())) {
            in.transferTo(out);
        }
    }

    /** 下载响应头（文件名 RFC 5987 编码，中文名不乱码）。 */
    public static String contentDisposition(String filename) {
        String enc = URLEncoder.encode(filename, StandardCharsets.UTF_8).replace("+", "%20");
        return "attachment; filename=\"download\"; filename*=UTF-8''" + enc;
    }

    // ===== 权限与校验 =====

    /** 普通用户可见性：管理员短路，否则必须有该库授权（否则 403 无权限，不泄露库存在性以外信息）。 */
    private void requireVisible(Long kbId) {
        if (isAdmin()) {
            requireKbExists(kbId);
            return;
        }
        Long uid = currentUid();
        Integer n = jdbc.queryForObject(
                "SELECT COUNT(*) FROM kb_authorization WHERE kb_id = ? AND user_id = ?",
                Integer.class, kbId, uid);
        if (n == null || n == 0) {
            throw new BizException(403, "无权限");
        }
    }

    private void requireKbExists(Long kbId) {
        if (kbMapper.selectById(kbId) == null) {
            throw new BizException(404, "知识库不存在");
        }
    }

    private KbDocument requireDoc(Long docId) {
        KbDocument doc = documentMapper.selectById(docId);
        if (doc == null) {
            throw new BizException(404, "文档不存在");
        }
        return doc;
    }

    /** 策略参数解析：弹窗值 → 库默认 → 内置默认，逐层回落且全部经断言。 */
    private SplitParams resolveParams(KnowledgeBase kb, String strategy,
                                      Integer targetLength, Integer overlap, Integer headingLevel) {
        int t = targetLength != null ? targetLength
                : (kb.getDefaultTargetLength() != null ? kb.getDefaultTargetLength() : 500);
        int o = overlap != null ? overlap
                : (kb.getDefaultOverlap() != null ? kb.getDefaultOverlap() : 50);
        int h = headingLevel != null ? headingLevel
                : (kb.getDefaultHeadingLevel() != null ? kb.getDefaultHeadingLevel() : 2);
        return SplitParams.of(t, o, h);
    }

    /** 文档记录的策略名：弹窗选定优先，否则库默认。 */
    private String params0orName(String strategy, KnowledgeBase kb) {
        if (strategy != null && !strategy.isBlank()) {
            return strategy.trim().toUpperCase(Locale.ROOT);
        }
        return kb.getDefaultStrategy() == null ? "RECURSIVE_SEPARATOR" : kb.getDefaultStrategy();
    }

    private java.util.Map<Long, Integer> countChunks(List<Long> docIds) {
        if (docIds.isEmpty()) {
            return java.util.Map.of();
        }
        StringBuilder ph = new StringBuilder();
        for (int i = 0; i < docIds.size(); i++) {
            ph.append(i == 0 ? "?" : ",?");
        }
        var rows = jdbc.query(
                "SELECT doc_id, COUNT(*) FROM document_chunk WHERE doc_id IN (" + ph + ") GROUP BY doc_id",
                (rs, n) -> new Object[] {rs.getLong(1), rs.getInt(2)},
                docIds.toArray());
        java.util.Map<Long, Integer> out = new java.util.HashMap<>();
        for (Object[] r : rows) {
            out.put((Long) r[0], (Integer) r[1]);
        }
        return out;
    }

    private java.util.Map<Long, String> userNameMap(List<Long> uids) {
        if (uids.isEmpty()) {
            return java.util.Map.of();
        }
        List<SysUser> users = userMapper.selectByIds(uids);
        java.util.Map<Long, String> out = new java.util.HashMap<>();
        for (SysUser u : users) {
            out.put(u.getId(), u.getNickname() != null && !u.getNickname().isBlank()
                    ? u.getNickname() : u.getUsername());
        }
        return out;
    }

    private static String extensionOf(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot >= 0 ? filename.substring(dot + 1).toLowerCase(Locale.ROOT) : "";
    }

    private boolean isAdmin() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }

    private Long currentUid() {
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        return auth == null ? null : (Long) auth.getPrincipal();
    }

    private String currentUsername() {
        Long uid = currentUid();
        if (uid == null) {
            return null;
        }
        SysUser u = userMapper.selectById(uid);
        return u == null ? null : u.getUsername();
    }
}

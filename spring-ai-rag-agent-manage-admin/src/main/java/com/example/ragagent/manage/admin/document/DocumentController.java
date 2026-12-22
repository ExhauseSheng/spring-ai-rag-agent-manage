package com.example.ragagent.manage.admin.document;

import java.io.IOException;
import java.util.List;

import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.document.dto.DocView;

import jakarta.servlet.http.HttpServletResponse;

/**
 * 文档接口（功能设计 §6 契约 #7~#10）。
 *
 * <p>权限：写操作（上传/重解析/删除）仅管理员；读操作（列表/详情/下载）
 * 按授权（Service 内 requireVisible），curl 直调同样被拦。</p>
 */
@RestController
@RequestMapping("/api")
public class DocumentController {

    private final DocumentService documentService;

    public DocumentController(DocumentService documentService) {
        this.documentService = documentService;
    }

    /** 文档列表（契约 #7：库ID 入参；状态/分段数/失败原因出参）。 */
    @GetMapping("/knowledge-bases/{kbId}/documents")
    public Result<List<DocView>> list(@PathVariable Long kbId) {
        return Result.ok(documentService.list(kbId));
    }

    /** 上传文档（契约 #8：multipart 多文件 + 策略参数，状态=解析中）。 */
    @PostMapping("/knowledge-bases/{kbId}/documents")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<List<DocView>> upload(
            @PathVariable Long kbId,
            @RequestParam("files") List<MultipartFile> files,
            @RequestParam(value = "strategy", required = false) String strategy,
            @RequestParam(value = "targetLength", required = false) Integer targetLength,
            @RequestParam(value = "overlap", required = false) Integer overlap,
            @RequestParam(value = "headingLevel", required = false) Integer headingLevel,
            @RequestParam(value = "ocrMode", required = false) String ocrMode) {
        return Result.ok(documentService.upload(kbId, files, strategy, targetLength, overlap,
                headingLevel, ocrMode));
    }

    /** OCR 手动重识别（S39；管理员）：force，同引擎也允许真重跑。 */
    @PostMapping("/documents/{docId}/ocr")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<DocView> retryOcr(@PathVariable Long docId) {
        return Result.ok(documentService.retryOcr(docId));
    }

    /** 文档详情（分段页头部展示用）。 */
    @GetMapping("/documents/{docId}")
    public Result<DocView> detail(@PathVariable Long docId) {
        return Result.ok(documentService.detail(docId));
    }

    /** 重新解析（契约 #9：沿用文档自身策略）。 */
    @PutMapping("/documents/{docId}/reparse")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<DocView> reparse(@PathVariable Long docId) {
        return Result.ok(documentService.reparse(docId));
    }

    /** 删除文档（契约 #10：级联分段与存储对象；解析中 409）。 */
    @DeleteMapping("/documents/{docId}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable Long docId) {
        documentService.delete(docId);
        return Result.ok();
    }

    /**
     * 下载原文件（契约 #10：按授权——普通用户已拍板允许下载）。
     * 后端代理流式转发：先鉴权再出流，不暴露存储直链。
     */
    @GetMapping("/documents/{docId}/download")
    public void download(@PathVariable Long docId, HttpServletResponse response) throws IOException {
        // 先在 Service 内完成鉴权（403/404 由全局异常处理返回 JSON），再取元数据设响应头
        DocView doc = documentService.detail(docId);
        response.setContentType(MediaType.APPLICATION_OCTET_STREAM_VALUE);
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
                DocumentService.contentDisposition(doc.filename()));
        documentService.download(docId, response.getOutputStream());
    }
}

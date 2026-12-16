package com.example.ragagent.manage.admin.knowledge;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.knowledge.dto.BatchDeleteRequest;
import com.example.ragagent.manage.admin.knowledge.dto.BatchDeleteResult;
import com.example.ragagent.manage.admin.knowledge.dto.KbPage;
import com.example.ragagent.manage.admin.knowledge.dto.KbUpsertRequest;
import com.example.ragagent.manage.admin.knowledge.dto.KbView;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeBaseController {

    private final KnowledgeBaseService kbService;
    private final KnowledgeBaseBatchService kbBatchService;

    public KnowledgeBaseController(KnowledgeBaseService kbService,
                                   KnowledgeBaseBatchService kbBatchService) {
        this.kbService = kbService;
        this.kbBatchService = kbBatchService;
    }

    /**
     * 全量列表（契约 #3 旧形态）：保留给 ChatView 下拉选择知识库使用，不强制分页。
     * 分页场景请用 {@link #page}。
     */
    @GetMapping
    public Result<List<KbView>> list(@RequestParam(required = false) String search,
                                     Authentication auth) {
        return Result.ok(kbService.list(isAdmin(auth), search));
    }

    /**
     * 服务端分页（T3 口径 4）：MP 物理分页，20/页默认；total/size/current 均为 int。
     * 普通用户按授权过滤（与全量列表同源）。
     */
    @GetMapping("/page")
    public Result<KbPage> page(@RequestParam(defaultValue = "1") int page,
                               @RequestParam(defaultValue = "20") int size,
                               @RequestParam(required = false) String search,
                               Authentication auth) {
        return Result.ok(kbService.page(isAdmin(auth), search, page, size));
    }

    /**
     * 批量删除（T3 口径 1/2）：逐条尽力，整体 code=0，失败明细在 data.failures；
     * 仅管理员，越权由 GlobalExceptionHandler 统一返回 403。
     */
    @PostMapping("/batch-delete")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<BatchDeleteResult> batchDelete(@RequestBody BatchDeleteRequest request,
                                                 HttpServletRequest httpRequest) {
        return Result.ok(kbBatchService.batchDelete(request.ids(), httpRequest.getRemoteAddr()));
    }

    @PostMapping
    @PreAuthorize("hasRole('ADMIN')")
    public Result<KbView> create(@Valid @RequestBody KbUpsertRequest request) {
        return Result.ok(kbService.create(request));
    }

    /**
     * 库详情（M2-001 修复：文档页包屑与上传弹窗带出库默认策略依赖此接口）。
     * 读接口按授权（非 admin 须有该库授权，Service 内校验），不加 @PreAuthorize。
     */
    @GetMapping("/{id}")
    public Result<KbView> detail(@PathVariable Long id) {
        return Result.ok(kbService.detail(id));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<KbView> update(@PathVariable Long id, @Valid @RequestBody KbUpsertRequest request) {
        return Result.ok(kbService.update(id, request));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable Long id) {
        kbService.delete(id);
        return Result.ok();
    }

    private static boolean isAdmin(Authentication auth) {
        return auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
    }
}

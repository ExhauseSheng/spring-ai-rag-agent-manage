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
import com.example.ragagent.manage.admin.knowledge.dto.KbUpsertRequest;
import com.example.ragagent.manage.admin.knowledge.dto.KbView;

import jakarta.validation.Valid;

@RestController
@RequestMapping("/api/knowledge-bases")
public class KnowledgeBaseController {

    private final KnowledgeBaseService kbService;

    public KnowledgeBaseController(KnowledgeBaseService kbService) {
        this.kbService = kbService;
    }

    @GetMapping
    public Result<List<KbView>> list(@RequestParam(required = false) String search,
                                     Authentication auth) {
        boolean isAdmin = auth != null && auth.getAuthorities().stream()
                .anyMatch(a -> "ROLE_ADMIN".equals(a.getAuthority()));
        return Result.ok(kbService.list(isAdmin, search));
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
}

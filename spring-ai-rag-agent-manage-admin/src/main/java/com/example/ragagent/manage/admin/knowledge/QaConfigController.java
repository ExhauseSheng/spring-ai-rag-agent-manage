package com.example.ragagent.manage.admin.knowledge;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigUpdateRequest;
import com.example.ragagent.manage.admin.knowledge.dto.QaConfigView;

import jakarta.validation.Valid;

/**
 * 问答配置接口（排期 M3 #3；接口契约 #14）。
 * 读：按授权（普通用户只读页数据源，Service 内校验，不加 @PreAuthorize）；写：仅管理员。
 */
@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/qa-config")
public class QaConfigController {

    private final QaConfigService qaConfigService;

    public QaConfigController(QaConfigService qaConfigService) {
        this.qaConfigService = qaConfigService;
    }

    @GetMapping
    public Result<QaConfigView> get(@PathVariable Long kbId) {
        return Result.ok(qaConfigService.get(kbId));
    }

    @PutMapping
    @PreAuthorize("hasRole('ADMIN')")
    public Result<QaConfigView> update(@PathVariable Long kbId,
                                       @Valid @RequestBody QaConfigUpdateRequest request) {
        return Result.ok(qaConfigService.update(kbId, request));
    }
}

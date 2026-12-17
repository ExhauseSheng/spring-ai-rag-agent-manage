package com.example.ragagent.manage.admin.eval;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.eval.dto.QaTracePage;
import com.example.ragagent.manage.admin.eval.dto.QaTraceView;

/**
 * 检索 trace 查询（G11a，仅 ADMIN）：
 * GET /api/admin/search/traces?page=1&size=20&kbId=&mode=
 * GET /api/admin/search/traces/{id}
 */
@RestController
@RequestMapping("/api/admin/search")
@PreAuthorize("hasRole('ADMIN')")
public class QaTraceController {

    private final QaTraceService traceService;

    public QaTraceController(QaTraceService traceService) {
        this.traceService = traceService;
    }

    @GetMapping("/traces")
    public Result<QaTracePage> page(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) Long kbId,
                                    @RequestParam(required = false) String mode) {
        return Result.ok(traceService.page(page, size, kbId, mode));
    }

    @GetMapping("/traces/{id}")
    public Result<QaTraceView> detail(@PathVariable Long id) {
        return Result.ok(traceService.detail(id));
    }
}
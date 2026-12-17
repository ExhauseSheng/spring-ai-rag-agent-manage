package com.example.ragagent.manage.admin.retrieval;

import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;

/**
 * 混合检索管理接口（P1.1 G1）：v2 集合重建与进度查询（仅 ADMIN）。
 *
 * <p>POST /api/admin/search/rebuild：异步全量重建（幂等：drop → create → 回填，
 * 完成后自动加载并切换 ready）；GET /api/admin/search/rebuild/status：查询进度。
 * 重建期间 hybrid 检索降级纯向量。</p>
 */
@RestController
@RequestMapping("/api/admin/search")
@PreAuthorize("hasRole('ADMIN')")
public class RetrievalAdminController {

    private final MilvusV2IndexService indexService;

    public RetrievalAdminController(MilvusV2IndexService indexService) {
        this.indexService = indexService;
    }

    @PostMapping("/rebuild")
    public Result<MilvusV2IndexService.RebuildStats> rebuild() {
        if (indexService.isRunning()) {
            return Result.error(409, "重建正在进行中，请稍后查询进度");
        }
        indexService.rebuildAsync();
        return Result.ok(new MilvusV2IndexService.RebuildStats("STARTED", 0, 0, 0,
                System.currentTimeMillis(), 0, null));
    }

    @GetMapping("/rebuild/status")
    public Result<MilvusV2IndexService.RebuildStats> status() {
        return Result.ok(indexService.currentProgress());
    }
}
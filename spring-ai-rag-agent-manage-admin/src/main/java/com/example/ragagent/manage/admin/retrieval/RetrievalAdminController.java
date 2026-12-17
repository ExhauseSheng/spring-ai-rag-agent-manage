package com.example.ragagent.manage.admin.retrieval;

import java.util.concurrent.RejectedExecutionException;

import org.springframework.http.HttpStatus;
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
 *
 * <p><b>P1.1-S11 RV-001</b>：重建执行权在提交异步任务前用 CAS 抢占（消除双击并发互踩），
 * 抢不到返回真 HTTP 409；rebuild 线程池队列满（AbortPolicy）时返回 HTTP 503
 * （「系统繁忙」，与 409「已在重建」语义区分）。status 额外返回 {@code ready}。</p>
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
    public ResponseEntity<Result<MilvusV2IndexService.RebuildStats>> rebuild() {
        // 同步段抢占：必须在提交异步任务之前 CAS（否则窗口期内连点两次会并发 drop/create）
        if (!indexService.tryAcquireRebuild()) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Result.error(409, "重建正在进行中，请稍后查询进度"));
        }
        try {
            indexService.rebuildAsync();
        } catch (RejectedExecutionException e) {
            // TaskRejectedException（Spring 包装）是 RejectedExecutionException 的子类，一处覆盖
            // 独立 rebuild 线程池（core=1/queue=1/AbortPolicy）已满：明确的「系统繁忙」503
            indexService.releaseRebuild();
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Result.error(503, "系统繁忙，请稍后重试"));
        } catch (RuntimeException e) {
            indexService.releaseRebuild();
            throw e;
        }
        return ResponseEntity.ok(Result.ok(new MilvusV2IndexService.RebuildStats("STARTED", 0, 0, 0,
                System.currentTimeMillis(), 0, null, indexService.isReady())));
    }

    @GetMapping("/rebuild/status")
    public Result<MilvusV2IndexService.RebuildStats> status() {
        return Result.ok(indexService.currentStatus());
    }
}
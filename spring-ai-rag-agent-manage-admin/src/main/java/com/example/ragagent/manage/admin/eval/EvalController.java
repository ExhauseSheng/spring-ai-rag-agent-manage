package com.example.ragagent.manage.admin.eval;

import java.util.List;
import java.util.Map;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetImportRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalDatasetView;
import com.example.ragagent.manage.admin.eval.dto.EvalRunPage;
import com.example.ragagent.manage.admin.eval.dto.EvalRunRequest;
import com.example.ragagent.manage.admin.eval.dto.EvalRunView;

/**
 * 检索评测接口（G4，仅 ADMIN）：
 * POST /api/admin/eval/datasets/import、POST /api/admin/eval/runs、
 * GET /api/admin/eval/runs?page&size、GET /api/admin/eval/runs/{id}
 */
@RestController
@RequestMapping("/api/admin/eval")
@PreAuthorize("hasRole('ADMIN')")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/datasets/import")
    public Result<Map<String, Object>> importDataset(@RequestBody EvalDatasetImportRequest request) {
        return Result.ok(evalService.importDataset(request));
    }

    @PostMapping("/runs")
    public Result<Map<String, Object>> startRun(@RequestBody EvalRunRequest request) {
        return Result.ok(evalService.startRun(request));
    }

    /** 数据集列表（P1.1-S17 D）：供前端显示数据集名 / 发起评测下拉。 */
    @GetMapping("/datasets")
    public Result<List<EvalDatasetView>> datasets() {
        return Result.ok(evalService.listDatasets());
    }

    @GetMapping("/runs")
    public Result<EvalRunPage> runs(@RequestParam(defaultValue = "1") int page,
                                    @RequestParam(defaultValue = "20") int size,
                                    @RequestParam(required = false) Long datasetId) {
        return Result.ok(evalService.pageRuns(page, size, datasetId));
    }

    @GetMapping("/runs/{id}")
    public Result<EvalRunView> run(@PathVariable Long id) {
        return Result.ok(evalService.runDetail(id));
    }

    /** 历史 run 指标重算（P1.1-S19 P1-B）：仅 DONE；用落盘 hits + expected 重算，零召回。 */
    @PostMapping("/runs/{id}/recompute")
    public Result<Map<String, Object>> recompute(@PathVariable Long id) {
        return Result.ok(evalService.recomputeRunMetrics(id));
    }
}
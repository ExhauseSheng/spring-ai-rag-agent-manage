package com.example.ragagent.manage.admin.recall;

import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.recall.dto.RecallRequest;
import com.example.ragagent.manage.admin.recall.dto.RecallResult;

import jakarta.validation.Valid;

/**
 * 召回测试接口（排期 M3 #2；接口契约 #13，按授权）。
 * 路径：POST /api/knowledge-bases/{kbId}/recall-test
 * 读写语义：仅执行当次检索；会<b>异步</b>写一条 {@code qa_trace} 埋点（{@code traceId} 随响应返回），
 * 不写文档/知识库类数据。
 */
@RestController
@RequestMapping("/api/knowledge-bases/{kbId}/recall-test")
public class RecallController {

    private final RecallService recallService;

    public RecallController(RecallService recallService) {
        this.recallService = recallService;
    }

    @PostMapping
    public Result<RecallResult> test(@PathVariable Long kbId,
                                     @Valid @RequestBody RecallRequest request) {
        return Result.ok(recallService.recall(kbId, request.question(), request.topN(), request.threshold()));
    }
}

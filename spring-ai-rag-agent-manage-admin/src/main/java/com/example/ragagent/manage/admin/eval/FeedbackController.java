package com.example.ragagent.manage.admin.eval;

import java.util.List;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.eval.dto.FeedbackPage;
import com.example.ragagent.manage.admin.eval.dto.FeedbackRequest;
import com.example.ragagent.manage.admin.eval.dto.FeedbackView;

/**
 * 答案反馈（G8c）：
 * POST /api/feedback（登录即可；仅能反馈自己的 trace/session）
 * GET  /api/admin/feedback（ADMIN；分页 + rating 过滤 + trace 摘要）
 */
@RestController
@RequestMapping("/api")
public class FeedbackController {

    private final QaFeedbackService feedbackService;

    public FeedbackController(QaFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    @PostMapping("/feedback")
    public Result<FeedbackView> submit(@RequestBody FeedbackRequest request, Authentication auth) {
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        return Result.ok(feedbackService.submit(uid, request));
    }

    /** 当前用户某会话的反馈（历史消息刷新后预显评级；仅能查自己的会话）。 */
    @GetMapping("/feedback/mine")
    public Result<List<FeedbackView>> mine(@RequestParam String sessionId, Authentication auth) {
        Long uid = auth == null ? null : (Long) auth.getPrincipal();
        return Result.ok(feedbackService.mine(uid, sessionId));
    }

    @GetMapping("/admin/feedback")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<FeedbackPage> page(@RequestParam(defaultValue = "1") int page,
                                     @RequestParam(defaultValue = "20") int size,
                                     @RequestParam(required = false) String rating) {
        return Result.ok(feedbackService.page(page, size, rating));
    }
}
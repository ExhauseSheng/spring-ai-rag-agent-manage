package com.example.ragagent.manage.admin.usage;

import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.usage.dto.UsageSummary;

/**
 * 用量与成本报表（A1，仅 ADMIN）。
 *
 * <p>{@code GET /api/admin/usage/summary?from=yyyy-MM-dd&to=yyyy-MM-dd&kbId=&userId=&granularity=day|kb|user}</p>
 *
 * <p>参数刻意用 String 接收并在 Service 里校验：项目全局异常处理对
 * {@code MethodArgumentTypeMismatchException} 的兜底是 500（T5 记录的既有缺口），
 * 这里用 String + {@code BizException(400)} 保证非法日期/非法 id 返回 400 而不是 500。</p>
 */
@RestController
@RequestMapping("/api/admin/usage")
@PreAuthorize("hasRole('ADMIN')")
public class UsageController {

    private final UsageService usageService;

    public UsageController(UsageService usageService) {
        this.usageService = usageService;
    }

    @GetMapping("/summary")
    public Result<UsageSummary> summary(@RequestParam(required = false) String from,
                                        @RequestParam(required = false) String to,
                                        @RequestParam(required = false) String kbId,
                                        @RequestParam(required = false) String userId,
                                        @RequestParam(required = false) String granularity) {
        return Result.ok(usageService.summary(from, to, kbId, userId, granularity));
    }
}
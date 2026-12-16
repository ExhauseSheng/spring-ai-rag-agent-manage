package com.example.ragagent.manage.admin.dashboard;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.example.ragagent.manage.admin.common.Result;
import com.example.ragagent.manage.admin.dashboard.dto.DashboardOverview;

/**
 * 首页概览接口（M5-T2）。
 *
 * <p>登录即可访问（SecurityConfig: anyRequest().authenticated），数据范围由
 * {@link DashboardService} 按 {@link com.example.ragagent.manage.admin.knowledge.KbVisibilityPolicy}
 * 统一过滤——管理员全量，普通用户仅创建/被授权的库。</p>
 */
@RestController
@RequestMapping("/api/dashboard")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/overview")
    public Result<DashboardOverview> overview() {
        return Result.ok(dashboardService.overview());
    }
}
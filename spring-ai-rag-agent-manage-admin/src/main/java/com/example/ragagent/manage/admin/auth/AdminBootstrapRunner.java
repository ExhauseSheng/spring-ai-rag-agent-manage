package com.example.ragagent.manage.admin.auth;

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.example.ragagent.manage.admin.user.UserMapper;
import com.example.ragagent.manage.admin.user.entity.SysUser;

/**
 * 内置管理员初始化（首次启动）。
 *
 * <p>SEC-02 修复：初始密码绝不写入日志。初始密码来源：
 * 环境变量 {@code ADMIN_DEFAULT_PASSWORD}（映射到 {@code app.auth.default-password}）；
 * local/e2e/test profile 由各自配置显式提供 {@code admin123}（本地与 E2E 可用）。
 * 非本地 profile 下若密码为空或为弱默认 {@code admin123}，启动直接失败并提示配置环境变量。</p>
 */
@Component
public class AdminBootstrapRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(AdminBootstrapRunner.class);

    private final UserMapper userMapper;
    private final PasswordEncoder passwordEncoder;
    private final String defaultPassword;
    private final Environment environment;

    public AdminBootstrapRunner(UserMapper userMapper, PasswordEncoder passwordEncoder,
                                @Value("${app.auth.default-password:}") String defaultPassword,
                                Environment environment) {
        this.userMapper = userMapper;
        this.passwordEncoder = passwordEncoder;
        this.defaultPassword = defaultPassword;
        this.environment = environment;
    }

    @Override
    public void run(ApplicationArguments args) {
        String password = defaultPassword == null ? "" : defaultPassword.trim();
        // SEC-02：生产 profile 一律强制配置初始密码（即使 admin 已存在也启动失败，避免弱配置被忽略）
        if (password.isEmpty()) {
            throw new IllegalStateException(
                    "未配置管理员初始密码：请设置环境变量 ADMIN_DEFAULT_PASSWORD（或配置 app.auth.default-password）");
        }
        if (!isDevProfile() && "admin123".equals(password)) {
            throw new IllegalStateException(
                    "禁止在生产环境使用默认管理员密码 admin123：请通过环境变量 ADMIN_DEFAULT_PASSWORD 设置强密码");
        }
        Long count = userMapper.selectCount(new LambdaQueryWrapper<SysUser>()
                .eq(SysUser::getUsername, "admin"));
        if (count != null && count > 0) {
            return;
        }
        SysUser admin = new SysUser();
        admin.setUsername("admin");
        admin.setPassword(passwordEncoder.encode(password));
        admin.setNickname("管理员");
        admin.setRole("ADMIN");
        admin.setStatus(1);
        userMapper.insert(admin);
        // SEC-02：只记录账号名与来源，不记录任何形式的密码/片段
        log.info("Builtin admin account initialized: username=admin (initial password not logged; "
                + "configured via ADMIN_DEFAULT_PASSWORD / app.auth.default-password)");
    }

    /** local / e2e / test 允许显式配置的 admin123；其它 profile 视为生产必须强密码。 */
    private boolean isDevProfile() {
        List<String> profiles = new ArrayList<>();
        for (String p : environment.getActiveProfiles()) {
            profiles.add(p);
        }
        for (String p : environment.getDefaultProfiles()) {
            profiles.add(p);
        }
        return profiles.stream().anyMatch(p -> "local".equalsIgnoreCase(p)
                || "e2e".equalsIgnoreCase(p) || "test".equalsIgnoreCase(p));
    }
}
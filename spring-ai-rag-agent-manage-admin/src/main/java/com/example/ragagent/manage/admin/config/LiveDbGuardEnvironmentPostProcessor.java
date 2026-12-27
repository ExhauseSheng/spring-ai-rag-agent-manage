package com.example.ragagent.manage.admin.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 线上库启动护栏（EPP）：在 {@code ApplicationEnvironmentPreparedEvent} 阶段拦下指向线上库的启动。
 *
 * <p><b>时点</b>：配置数据（application.yml / profile / 命令行 / 环境变量）已全部加载，但
 * ApplicationContext 还没创建 —— 早于任何 Bean（含 DataSource、Flyway）。因此本类
 * <b>不创建 DataSource、不触碰数据库、不触发迁移</b>，只读一个 property 后抛异常。</p>
 *
 * <p><b>顺序</b>：{@link Ordered#LOWEST_PRECEDENCE}（ConfigData 之后、其它 EPP 与 Bean 之前）。</p>
 *
 * <p><b>正式部署</b>：连线上库必须显式设 {@code ALLOW_LIVE_DB=true}（环境变量或 -D）。</p>
 */
public class LiveDbGuardEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    /** ConfigData 之后执行即可；LOWEST_PRECEDENCE 保证不会早于 application.yml 加载。 */
    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String url = environment.getProperty("spring.datasource.url");
        LiveDbGuard.check(url, environment);
    }
}
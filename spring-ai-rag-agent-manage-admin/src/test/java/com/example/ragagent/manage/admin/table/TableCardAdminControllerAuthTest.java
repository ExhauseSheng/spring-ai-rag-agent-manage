package com.example.ragagent.manage.admin.table;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;

/**
 * P1：表卡片管理端点必须 **类级 ADMIN 保护**（工程上已 @EnableMethodSecurity；
 * 方法级安全由此注解生效）。非管理员 403 由 app 级演练再验一次。
 */
class TableCardAdminControllerAuthTest {

    @Test
    void controllerIsAdminOnly() {
        PreAuthorize annotation = TableCardAdminController.class.getAnnotation(
                PreAuthorize.class);
        assertThat(annotation).as("类级必须标注 @PreAuthorize").isNotNull();
        assertThat(annotation.value()).contains("hasRole('ADMIN')");
    }

    @Test
    void allEndpointsAreCoveredByClassLevelRule() {
        int endpoints = 0;
        for (Method method : TableCardAdminController.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(GetMapping.class)
                    || method.isAnnotationPresent(PostMapping.class)) {
                endpoints++;
            }
        }
        assertThat(endpoints).as("search/preview/reconcile 三个端点").isGreaterThanOrEqualTo(3);
        // 类级规则对全部方法生效：不允许任何端点用 permitAll 之类的覆盖
        for (Method method : TableCardAdminController.class.getDeclaredMethods()) {
            PreAuthorize methodLevel = method.getAnnotation(PreAuthorize.class);
            assertThat(methodLevel == null || methodLevel.value().contains("hasRole('ADMIN')"))
                    .as("方法级不得放宽权限：%s", method.getName()).isTrue();
        }
    }
}
package com.example.ragagent.manage.admin.knowledge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.example.ragagent.manage.admin.knowledge.dto.KbPage;
import com.example.ragagent.manage.admin.knowledge.entity.KnowledgeBase;
import com.example.ragagent.manage.admin.storage.StorageService;

/**
 * BD-003 复测（结构化断言）：直接捕获 {@code page()} 交给 MyBatis 的 Wrapper，
 * 断言实际生成的分页 SQL 片段带有唯一键兜底排序，而不是只靠集成测试「碰巧稳定」。
 */
class KnowledgeBasePageSqlTest {

    private KnowledgeBaseMapper kbMapper;
    private KnowledgeBaseService service;

    @BeforeEach
    void setUp() {
        // LambdaQueryWrapper 解析列名依赖 MP 的实体元数据缓存；纯单测无 SqlSessionFactory，
        // 需手工初始化一次（与启动时 mapper 扫描做的事等价）。
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), KnowledgeBase.class);

        kbMapper = mock(KnowledgeBaseMapper.class);
        service = new KnowledgeBaseService(kbMapper, mock(JdbcTemplate.class),
                mock(StorageService.class),
                mock(com.example.ragagent.manage.admin.chunk.VectorSyncService.class),
                new com.example.ragagent.manage.admin.table.NoopTableIngestHook());
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    private Wrapper<KnowledgeBase> captureWrapper(boolean isAdmin) {
        ArgumentCaptor<Wrapper<KnowledgeBase>> captor = ArgumentCaptor.forClass(Wrapper.class);
        when(kbMapper.selectPage(any(), captor.capture())).thenAnswer(inv -> {
            Page<KnowledgeBase> p = inv.getArgument(0);
            p.setRecords(List.of());
            p.setTotal(0);
            return p;
        });
        service.page(isAdmin, null, 1, 20);
        return captor.getValue();
    }

    @Test
    void pageSqlOrdersByCreatedAtThenIdSoTiesAreDeterministic() {
        String segment = captureWrapper(true).getCustomSqlSegment();

        assertThat(segment).as("必须按 created_at 倒序").contains("created_at DESC");
        assertThat(segment).as("BD-003：必须再按唯一键 id 倒序兜底，否则同秒多行跨页会重复/遗漏")
                .contains("id DESC");
        assertThat(segment.indexOf("created_at DESC"))
                .as("id 必须是次级排序键（在 created_at 之后）")
                .isLessThan(segment.indexOf("id DESC"));
    }

    @Test
    void nonAdminSqlScopesToAuthorizedKbIdsFromAuthenticatedPrincipal() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                4321L, null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        String segment = captureWrapper(false).getCustomSqlSegment().replaceAll("\\s+", " ");

        // uid 来自认证主体（Long），渲染为不带引号的整数；结构上无法承载引号/注释
        assertThat(segment).contains("SELECT kb_id FROM kb_authorization WHERE user_id = 4321");
        assertThat(segment).doesNotContain("'").doesNotContain("--").doesNotContain(";");
    }

    /**
     * 注入面结论的结构性证据：currentUid() 是 {@code (Long) auth.getPrincipal()} 强制转型。
     * 若认证主体不是 Long（例如被换成可控字符串），会直接 ClassCastException，而不会把字符串
     * 拼进 SQL——因此该 inSql 拼接不存在「字符串来自请求」的路径。
     */
    @Test
    void stringPrincipalIsRejectedByCastInsteadOfBeingConcatenated() {
        SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken(
                "1 OR 1=1 --", null, List.of(new SimpleGrantedAuthority("ROLE_USER"))));

        assertThatThrownBy(() -> service.page(false, null, 1, 20))
                .as("非 Long 主体必须转型失败，绝不能被拼进 SQL")
                .isInstanceOf(ClassCastException.class);
    }

    @Test
    void adminPathHasNoAuthorizationInSql() {
        String segment = captureWrapper(true).getCustomSqlSegment();
        assertThat(segment).doesNotContain("kb_authorization");
    }

    @Test
    void pageClampsNegativePageAndZeroSize() {
        KbPage result = service.page(true, null, -5, 0);
        assertThat(result.current()).isEqualTo(1);
        assertThat(result.size()).isEqualTo(1);
    }
}

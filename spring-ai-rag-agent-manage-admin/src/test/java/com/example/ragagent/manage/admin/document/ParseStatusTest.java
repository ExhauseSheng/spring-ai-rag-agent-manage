package com.example.ragagent.manage.admin.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.common.BizException;

/**
 * 文档解析状态机单测（排期 M2 工程验收项："状态机非法迁移有单测"）。
 *
 * <pre>
 * PARSING → SUCCESS / FAILED      合法（解析完成）
 * SUCCESS / FAILED → PARSING      合法（重新解析）
 * PARSING → PARSING               非法（禁止重入，409）
 * SUCCESS → FAILED 等终态间直转  非法（必须经由重新解析）
 * </pre>
 */
class ParseStatusTest {

    // ===== 合法迁移 =====

    @Test
    void legalTransitions() {
        assertThat(ParseStatus.PARSING.transitionTo(ParseStatus.SUCCESS)).isEqualTo(ParseStatus.SUCCESS);
        assertThat(ParseStatus.PARSING.transitionTo(ParseStatus.FAILED)).isEqualTo(ParseStatus.FAILED);
        // 重新解析：终态回解析中
        assertThat(ParseStatus.SUCCESS.transitionTo(ParseStatus.PARSING)).isEqualTo(ParseStatus.PARSING);
        assertThat(ParseStatus.FAILED.transitionTo(ParseStatus.PARSING)).isEqualTo(ParseStatus.PARSING);
    }

    // ===== 非法迁移（409）=====

    @Test
    void parsingCannotTransitionToParsing() {
        // 解析中禁止重入（并发重复触发的防线）
        assertThatThrownBy(() -> ParseStatus.PARSING.transitionTo(ParseStatus.PARSING))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法状态迁移")
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));
    }

    @Test
    void terminalStatesCannotTransitionToEachOther() {
        // SUCCESS/FAILED 之间不能直转——必须先回 PARSING（重新解析）
        assertThatThrownBy(() -> ParseStatus.SUCCESS.transitionTo(ParseStatus.FAILED))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法状态迁移");
        assertThatThrownBy(() -> ParseStatus.FAILED.transitionTo(ParseStatus.SUCCESS))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("非法状态迁移");
        // 终态也不能直接"完成"
        assertThatThrownBy(() -> ParseStatus.SUCCESS.transitionTo(ParseStatus.SUCCESS))
                .isInstanceOf(BizException.class);
        assertThatThrownBy(() -> ParseStatus.FAILED.transitionTo(ParseStatus.FAILED))
                .isInstanceOf(BizException.class);
    }

    // ===== 解析中禁止删除/重解析 =====

    @Test
    void parsingBlocksDeletionAndReparse() {
        assertThatThrownBy(ParseStatus.PARSING::assertNotParsing)
                .isInstanceOf(BizException.class)
                .hasMessageContaining("任务进行中")
                .satisfies(e -> assertThat(((BizException) e).getStatus()).isEqualTo(409));
        // 终态不拦截
        ParseStatus.SUCCESS.assertNotParsing();
        ParseStatus.FAILED.assertNotParsing();
    }

    // ===== 状态判定与脏数据兜底 =====

    @Test
    void terminalDetection() {
        assertThat(ParseStatus.PARSING.isTerminal()).isFalse();
        assertThat(ParseStatus.SUCCESS.isTerminal()).isTrue();
        assertThat(ParseStatus.FAILED.isTerminal()).isTrue();
    }

    @Test
    void unknownStatusFallsBackToParsingConservatively() {
        // 脏数据按"解析中"处理最保守：阻止删除/重解析，避免误操作丢数据
        assertThat(ParseStatus.from("GARBAGE")).isEqualTo(ParseStatus.PARSING);
        assertThat(ParseStatus.from(null)).isEqualTo(ParseStatus.PARSING);
        assertThat(ParseStatus.from(" success ")).isEqualTo(ParseStatus.SUCCESS);
    }
}

package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * B1-A：查表题路由规则（纯正则 + 全局开关，不查库不调模型）。
 *
 * <p>精度证据：99 题里只允许命中 T01/T02/T03/T04/M01，<b>20 道 no_answer 必须 0 命中</b>；
 * 「第 N 题」单独出现不算（必须再带查找词），避免把普通指代题也拉去 hybrid。</p>
 */
class TableLookupRouterTest {

    private static TableLookupRouter router(boolean enabled) {
        RetrievalProperties props = new RetrievalProperties();
        props.getTableRoute().setEnabled(enabled);
        return new TableLookupRouter(props);
    }

    // ===== 正例：题库里的 5 道（4 道表题 + 1 道多跳速查表）=====

    @ParameterizedTest
    @ValueSource(strings = {
        "《Children with auditory problems》第 4 题（段落信息配对）的答案字母是什么？",
        "《Venus in transit》第 18 题人物信息配对的答案是谁？",
        "《A neuroscientist reveals how to think differently》第 34 题的判断答案是什么？",
        "《Attitudes to language》第 9 题选词填空的答案字母是什么？",
        "《剑9》T2P2 第25题与 T2P3 第36题在答案速查表中的答案分别是什么？",
    })
    void realTableQuestionsAreRouted(String question) {
        TableLookupRouter.Route route = router(true).route(question);
        assertThat(route.applied()).isTrue();
        assertThat(route.pattern()).isNotBlank();
    }

    @Test
    void explicitTableKwIsEnoughWithoutNumberedQuestion() {
        assertThat(router(true).route("这张答案速查表里 D 选项是什么？").pattern())
                .as("显式速查表不需要「第N题」").isEqualTo(TableLookupRouter.PATTERN_EXPLICIT_TABLE);
        assertThat(router(true).route("给我答案表").applied()).isTrue();
    }

    @Test
    void numberedQuestionPlusLookupWordIsRequired() {
        TableLookupRouter r = router(true);
        assertThat(r.route("第 9 题选词填空的答案字母是什么？").pattern())
                .isEqualTo(TableLookupRouter.PATTERN_NUMBERED_LOOKUP);
        assertThat(r.route("第 3 题讲的是什么？").applied())
                .as("只有「第N题」不带查找词 → 不路由").isFalse();
        assertThat(r.route("第 3 题").applied()).isFalse();
        assertThat(r.route("第１２题").applied()).as("全角数字不算「N」").isFalse();
    }

    @Test
    void englishLookupWordsAreCaseInsensitive() {
        TableLookupRouter r = router(true);
        assertThat(r.route("第 7 题是 TRUE 还是 FALSE？").applied()).isTrue();
        assertThat(r.route("第 8 题选 true/false").applied()).isTrue();
        assertThat(r.route("第 9 题是 NOT GIVEN 吗？").applied()).isTrue();
    }

    @Test
    void whitespaceInsideNumberedQuestionIsTolerated() {
        assertThat(router(true).route("第4题的答案字母").applied()).isTrue();
        assertThat(router(true).route("第  4  题 的 答案").applied()).isTrue();
    }

    // ===== 反例：D（direct）/ P（paraphrase）/ 多跳单文档 =====

    @ParameterizedTest
    @ValueSource(strings = {
        "珀金（William Henry Perkin）是哪一年、在哪里出生的？",
        "珀金几岁进入皇家化学学院？",
        "1856 年时奎宁（抗疟药）的市场供应出现了什么情况？",
        "珀金在决定投产染料前，向谁征询了商业建议？",
        "SETI 扫描外星信号使用的射电频段是多少？金星凌日观测最终把日地距离定为多少公里？",
        "珀金少年时对哪些领域产生了早期兴趣；人类直到什么时候才有能力系统搜寻附近恒星？",
    })
    void nonTableQuestionsAreNotRouted(String question) {
        assertThat(router(true).route(question).applied()).isFalse();
    }

    /**
     * 20 道 no_answer 必须逐题 0 命中（路由把无答案题变成 hybrid 有命中会直接打坏拒答率）。
     */
    @ParameterizedTest
    @ValueSource(strings = {
        "珀金的妻子是谁？",
        "珀金是否获得过诺贝尔奖？",
        "深海鮟鱇鱼的天敌是什么？",
        "剑9 里关于量子计算的讨论主要观点是什么？",
        "气候变暖对海龟的性别比例有什么影响？",
        "珀金的子女分别叫什么名字？",
        "珀金的去世年份和死因是什么？",
        "SETI 计划在 2024 年的年度预算是多少？",
        "中国的 FAST 射电望远镜参与了哪次地外信号探测？",
        "2024 年诺贝尔文学奖得主是谁？",
        "加拉帕戈斯象龟的平均寿命是多少年？",
        "听觉研究是在新西兰哪座城市完成的？",
        "Gregory Berns 的出生日期是哪一天？",
        "《物种起源》首次出版于哪一年？",
        "该知识库平台支持的最大上传文件是多少 MB？",
        "剑9 T2P1 的作者是谁？",
        "雅思考试报名费是多少？",
        "奥运会男子百米冠军的纪录是多少？",
        "深海鮟鱇鱼的寿命有多长？",
        "詹姆斯·韦伯空间望远镜的发射日期是什么？",
    })
    void noAnswerQuestionsAreNeverRouted(String question) {
        assertThat(router(true).route(question).applied()).isFalse();
    }

    // ===== 开关与入参 =====

    @Test
    void globalSwitchOffDisablesRoutingEvenForExplicitTableQuestions() {
        TableLookupRouter off = router(false);
        assertThat(off.route("答案速查表里第 4 题是什么？").applied()).isFalse();
        assertThat(off.isEnabled()).isFalse();
    }

    @Test
    void defaultIsOff() {
        assertThat(new TableLookupRouter(new RetrievalProperties()).isEnabled())
                .as("新路径默认关闭，评测臂显式开").isFalse();
    }

    @Test
    void oversizedQuestionNumberDoesNotBlowUpButYieldsNoNumbers() {
        // P1：第 999999999999 题 曾因 Integer.parseInt 抛 NumberFormatException → 全局 500
        TableLookupRouter.Route route = router(true).route("第 999999999999 题的答案是什么？");
        assertThat(route.applied()).isTrue();
        assertThat(TableLookupRouter.questionNumbers("第 999999999999 题的答案是什么？"))
                .as("解析不出来 → 无题号 → 守卫按无证据拒答").isEmpty();

        assertThat(TableLookupRouter.questionNumbers(
                "第 " + (Integer.MAX_VALUE + 1L) + " 题与第 " + Integer.MAX_VALUE + " 题的答案"))
                .as("Integer.MAX_VALUE 仍是合法题号，+1 被跳过").containsExactly(Integer.MAX_VALUE);
    }

    @Test
    void compoundQuestionNumbersAreAllExtracted() {
        assertThat(TableLookupRouter.questionNumbers("第 4、5 题的答案分别是什么？"))
                .containsExactly(4, 5);
        assertThat(TableLookupRouter.questionNumbers("第 4-6 题的答案是什么？"))
                .containsExactly(4, 5, 6);
        assertThat(TableLookupRouter.questionNumbers("第4和5题选词填空")).containsExactly(4, 5);
        assertThat(TableLookupRouter.questionNumbers("第 4，5 题的配对答案")).containsExactly(4, 5);
        assertThat(router(true).route("第 4、5 题的答案分别是什么？").pattern())
                .isEqualTo(TableLookupRouter.PATTERN_NUMBERED_LOOKUP);
    }

    @Test
    void hugeRangeIsNotExpandedUnbounded() {
        assertThat(TableLookupRouter.questionNumbers("第 1-9999 题的答案")).hasSize(2)
                .containsExactly(1, 9999);
    }

    @Test
    void evidenceAcceptsOnlyAnswerRowShapes() {
        assertThat(TableLookupRouter.hasNumberEvidence("| 9 | C | 选词填空 |", 9)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("9. C 选词填空", 9)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("笔记：(9) 答案是 B", 9)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("见第 9 题", 9)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("行首\n  9 | B", 9)).isTrue();
    }

    @Test
    void evidenceRejectsPageNumbersPricesAndIsbn() {
        // P2-1：页码 / 金额 / ISBN 都不是题行证据（旧实现「任意独立数字」会误放行）
        assertThat(TableLookupRouter.hasNumberEvidence("本页为第 99 页", 99)).isFalse();
        assertThat(TableLookupRouter.hasNumberEvidence("价格 99 元", 99)).isFalse();
        assertThat(TableLookupRouter.hasNumberEvidence("ISBN 978-99-1234", 99)).isFalse();
        assertThat(TableLookupRouter.hasNumberEvidence("共 99 条记录", 99)).isFalse();
    }

    @Test
    void loneNumberLineIsNotEvidence() {
        // 雅思书/PDF 文字层里页码常常就是单独一行的 99 → 不得当成题号证据（delta 复审 P2）
        assertThat(TableLookupRouter.hasNumberEvidence("第 3 页\n99\n第 5 页", 99)).isFalse();
        assertThat(TableLookupRouter.hasNumberEvidence("前言\n\n99  \n", 99)).isFalse();
    }

    @Test
    void oversizedQuestionIsNotRouted() {
        // DoS 护栏：>2000 字符不路由（不报错、不拒请求，只是退回原检索路径）
        String longQuestion = "第 1 题的答案是什么？" + "补充说明".repeat(500);
        assertThat(longQuestion.length()).isGreaterThan(TableLookupRouter.MAX_ROUTABLE_QUESTION_CHARS);
        assertThat(router(true).route(longQuestion).applied()).isFalse();
    }

    @Test
    void normalLengthQuestionIsStillRouted() {
        String question = "第 4 题（段落信息配对）的答案字母是什么？" + "背景".repeat(400);
        assertThat(question.length()).isLessThanOrEqualTo(TableLookupRouter.MAX_ROUTABLE_QUESTION_CHARS);
        assertThat(router(true).route(question).applied()).isTrue();
    }

    @Test
    void questionNumbersAreCappedAtThirtyTwo() {
        // DoS 护栏：「第1、2、…、100题」不得膨胀出 100 个题号
        StringBuilder sb = new StringBuilder("第");
        for (int i = 1; i <= 100; i++) {
            sb.append(i).append(i == 100 ? "" : "、");
        }
        sb.append("题的答案是什么？");

        assertThat(TableLookupRouter.questionNumbers(sb.toString()))
                .hasSize(TableLookupRouter.MAX_QUESTION_NUMBERS);
    }

    @Test
    void evidenceScanIsCappedAt4096Chars() {
        // DoS 护栏：题号证据只在 5000 位后 → 不扫到 ⇒ 不算证据；放在前 4096 内仍算
        String padding = "无关正文。".repeat(900);
        String lateEvidence = padding + "99. 配对题答案：C";
        assertThat(lateEvidence.length()).isGreaterThan(TableLookupRouter.MAX_EVIDENCE_SCAN_CHARS);
        assertThat(TableLookupRouter.hasNumberEvidence(lateEvidence, 99)).isFalse();

        String earlyEvidence = "99. 配对题答案：C" + padding;
        assertThat(TableLookupRouter.hasNumberEvidence(earlyEvidence, 99)).isTrue();
    }

    @Test
    void sectionNumberIsNotEvidenceButDottedAnswerIs() {
        // P3-1：`1.1 安装步骤` 是章节号，不是「第 1 题」的证据
        assertThat(TableLookupRouter.hasNumberEvidence("1.1 安装步骤", 1)).isFalse();
        assertThat(TableLookupRouter.hasNumberEvidence("1. Setup\n步骤说明", 1)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("第 1 题的答案", 1)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("| 1 | B |", 1)).isTrue();
    }

    @Test
    void dottedNumberLineIsEvidence() {
        assertThat(TableLookupRouter.hasNumberEvidence("99. 配对题答案：C", 99)).isTrue();
        assertThat(TableLookupRouter.hasNumberEvidence("行首\n99、选词填空 B", 99)).isTrue();
    }

    @Test
    void chineseNumeralsParseCorrectly() {
        assertThat(TableLookupRouter.questionNumbers("第十二题的答案")).containsExactly(12);
        assertThat(TableLookupRouter.questionNumbers("第二十题的答案")).containsExactly(20);
        assertThat(TableLookupRouter.questionNumbers("第一百零五题的答案")).containsExactly(105);
    }

    @Test
    void nullAndBlankQuestionsAreNotRouted() {
        TableLookupRouter r = router(true);
        assertThat(r.route(null).applied()).isFalse();
        assertThat(r.route("   ").applied()).isFalse();
    }

    /**
     * 已登记的误伤面（§1.2）：产品侧「第 3 题答案是什么」这类无答案题在路由层无法判定答案存在性，
     * 会命中规则。本轮接受该风险（验收用 20 道 no_answer 拒答不降守住）。
     */
    @Test
    void documentedFalsePositiveIsAccepted() {
        assertThat(router(true).route("第 3 题的答案是什么？").applied()).isTrue();
    }
}
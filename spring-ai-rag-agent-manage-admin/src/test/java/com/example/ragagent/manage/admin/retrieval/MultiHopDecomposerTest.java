package com.example.ragagent.manage.admin.retrieval;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/**
 * B1-B 分解规则：27 道多跳 + D07 必须拆；D08（第二段仅 7 字）与 20 道 no_answer 必须 0 拆；
 * direct/paraphrase 除 D07 外零拆；「第4、5题」是同题多题号，不是多跳。
 */
class MultiHopDecomposerTest {

    private static MultiHopDecomposer decomposer(boolean enabled) {
        RetrievalProperties props = new RetrievalProperties();
        props.getMultihop().setEnabled(enabled);
        return new MultiHopDecomposer(props);
    }

    private static final String[] MULTIHOP_QUESTIONS = {
            "《剑9》T2P2 第25题与 T2P3 第36题在答案速查表中的答案分别是什么？",
            "SETI 扫描外星信号使用的射电频段是多少？金星凌日观测最终把日地距离定为多少公里？",
            "珀金少年时对哪些领域产生了早期兴趣；人类直到什么时候才有能力系统搜寻附近恒星？",
            "珀金试图用什么原料制造奎宁；自闭症儿童对哪些声音感到痛苦？",
            "澳大利亚的搜寻使用了哪座射电望远镜；金星被什么包围导致计时困难？",
            "自闭症如何影响儿童的学习和思考；文中如何定义反传统思考者？",
            "哈雷认为用金星能把日地距离测到什么精度；普里斯特利认为语言的唯一标准是什么？",
            "金星凌日成对出现的时间间隔是多久；文中把哪种语言变体视为标准书面语？",
            "勒让蒂最初把观测站设在哪里；大脑为理解感官输入会采用什么？",
            "公开演讲恐惧影响多大比例的人群；哪位 18 世纪学者写了《英语语法初阶》？",
            "规定派最依赖什么来判断用法；珀金在霍夫曼手下多久后成为其最年轻的助手？",
            "哈雷预测金星在哪两个年份穿过日面；勒让蒂看到了什么天文现象？",
            "神经经济学为何诞生；感知与什么相互交织？",
            "文中认为感知是什么的产物；大脑接收的每个刺激有什么特点？",
            "为什么成功的反传统思考者如此少见；大脑面临的根本问题是什么？",
            "珀金不久后取得的科学突破给他带来了什么；1856 年假期，珀金在自家哪一层实验室工作？",
            "实验失败后，珀金意外得到了什么；珀金意识到紫色溶液可以用来做什么？",
            "意识到突破的重要性后，珀金立刻做了什么；在谁的帮助下，珀金在伦敦附近建起了工厂？",
            "哪位法国皇后让这种新颜色获得了商业助推；历史上纺织染料来自哪些天然来源？",
            "天然染料有哪些缺点；文中把 SETI 比作纯科学机器中的什么？",
            "其他文明的年龄可能落在什么范围；更古老的文明可能给人类什么？",
            "搜寻项目分为几部分；无定向搜寻以什么灵敏度监测全天空？",
            "定向搜寻使用了什么样的望远镜；早期搜寻集中在哪个频段？",
            "文中用怎样夸张的形象描述可能的外星生命；很久以前，所有生物生活在哪里？",
            "鱼龙与哪个史前类群生活在同一时代；现代陆龟的祖先何时重新回到陆地？",
            "鱼龙化石的外形像什么；教室里的背景噪音会变成什么？",
            "教育系统中存在许多什么样的儿童；改善学习环境可能带来什么？"
    };

    private static final String[] NO_ANSWER_QUESTIONS = {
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
            "詹姆斯·韦伯空间望远镜的发射日期是什么？"
    };

    private static final String[] PLAIN_QUESTIONS = {
            "珀金（William Henry Perkin）是哪一年、在哪里出生的？",
            "珀金几岁进入皇家化学学院？",
            "世界上第一批合成染色织物是哪一年生产出来的？",
            "是谁最早发现并鼓励珀金的化学天赋？",
            "SETI 科学家在讨论'人类是否孤独'时，对 UFO 的态度是什么？",
            "SETI 定向搜索使用的世界最大射电望远镜分别位于哪里？",
            "新西兰对学龄儿童听力损失的研究持续了多久？结论比例是多少？",
            "1856 年时奎宁（抗疟药）的市场供应出现了什么情况？",
            "珀金在决定投产染料前，向谁征询了商业建议？",
            "珀金发明的合成染料如今在医学上还被用于什么方向？",
            "SETI 科学家假设外星生命应当具备怎样的化学基础？",
            "按文中估计，平均多少颗恒星中可能有一颗带生命的行星？",
            "耶鲁大学的两位研究者测量了多少种现存龟类的骨骼？",
            "现代陆龟的祖先在演化史上经历了什么？",
            "反传统思考者（iconoclast）的大脑有什么不同之处？",
            "描述派与规定派的对立被类比成什么政治框架？",
            "这位化学家把重铬酸钾和酒精加入苯胺后，最终得到了什么颜色的液体？",
            "文中引用一位法国科学家的话，说机会只偏爱什么样的人？",
            "这位发明者离开学院后，促成了哪个行业的现代开端？",
            "这种新染料最先在哪个国家的时尚女性中流行？",
            "英国女王曾穿着什么颜色的礼服公开露面，让这种颜色在英国也风靡？",
            "这些人工染料被用来给哪类原本肉眼不可见的生物染色？",
            "研究者借助染料识别出了哪三种杆菌？",
            "人类对地外文明的无线电搜寻，断断续续进行了多长时间？",
            "科学家认为，仅仅探测到什么就足以回答“宇宙中是否只有我们”？",
            "像地球这样的行星，寿命通常有多长？",
            "澳大利亚的搜寻使用了新南威尔士州的哪座射电望远镜？",
            "美国国会曾连续十年每年拨给航天机构多少资金用于搜寻？",
            "定向搜寻计划要覆盖附近多少颗最有希望的恒星？",
            "定向搜寻使用的信号频率范围是多少？",
            "哪一种小型天线阵列被用于全天空扫描？",
            "被搜寻的恒星距离地球大约多远？",
            "外星文明的信号到达我们这里需要多长时间？",
            "文中列举的成功登陆陆地的多足动物包括哪两类？",
            "鲸和海牛回到海洋后，还会上岸繁殖吗？",
            "鱼龙与哪个史前动物类群生活在同一时代？",
            "两栖物种在三角图上大致位于哪两个集群之间？",
            "这两种早期化石龟被判定生活在什么环境？",
            "这些龟最后又回到了哪里，其中一些还生活在最干旱的沙漠？",
            "近期学习趋势强调多人、多工具之间的哪种互动？",
            "世界卫生组织成立的工作组要评估学校教室的哪两项指标？",
            "课堂杂音会削弱学生的什么？",
            "教育系统中可能存在许多未被诊断、被称为什么样的残疾的孩子？",
            "对成功的教育而言，哪一因素被认为极其重要？",
            "天文学家把观测位置差异造成的天体位置偏差称为什么角？",
            "日地距离在天文学上被称为什么单位？"
    };

    private static final String D07 = "海龟与鲸、儒艮相比，在'回归海洋'这件事上有什么不同？";
    private static final String D08 = "新西兰对学龄儿童听力损失的研究持续了多久？结论比例是多少？";


    @Test
    void everyMultihopQuestionIsDecomposed() {
        MultiHopDecomposer decomposer = decomposer(true);
        for (String question : MULTIHOP_QUESTIONS) {
            MultiHopDecomposer.Result result = decomposer.decompose(question);
            assertThat(result.decomposed()).as(question).isTrue();
            assertThat(result.subQueries().size()).as(question).isBetween(2, 3);
            assertThat(result.subQueries().stream().noneMatch(String::isBlank)).as(question).isTrue();
        }
    }

    @Test
    void directCompareQuestionIsDecomposedButShortSecondClauseIsNot() {
        MultiHopDecomposer decomposer = decomposer(true);
        MultiHopDecomposer.Result compared = decomposer.decompose(D07);
        assertThat(compared.decomposed()).isTrue();
        assertThat(compared.subQueries()).hasSize(3);
        assertThat(compared.subQueries().get(0)).startsWith("海龟");

        assertThat(decomposer.decompose(D08).decomposed())
                .as("D08 第二段只有 7 字 → 不拆").isFalse();
    }

    @Test
    void noAnswerQuestionsAreNeverDecomposed() {
        MultiHopDecomposer decomposer = decomposer(true);
        for (String question : NO_ANSWER_QUESTIONS) {
            assertThat(decomposer.decompose(question).decomposed()).as(question).isFalse();
        }
    }

    @Test
    void plainDirectAndParaphraseAreNotDecomposed() {
        MultiHopDecomposer decomposer = decomposer(true);
        for (String question : PLAIN_QUESTIONS) {
            assertThat(decomposer.decompose(question).decomposed()).as(question).isFalse();
        }
    }

    @Test
    void compoundQuestionNumbersAreNotMultiHop() {
        // 「第4、5题」是同题多题号（A 的 table-route/守卫处理），拆了会丢题号语义
        assertThat(decomposer(true).decompose("第 4、5 题的答案分别是什么？").decomposed()).isFalse();
    }

    @Test
    void switchOffDisablesDecompositionEntirely() {
        MultiHopDecomposer off = decomposer(false);
        assertThat(off.decompose(MULTIHOP_QUESTIONS[0]).decomposed()).isFalse();
    }

    @Test
    void tooManyClausesAreNotDecomposed() {
        String fourClauses = "珀金哪年出生；他几岁入学；他做什么工作；他哪年去世？";
        assertThat(decomposer(true).decompose(fourClauses).decomposed()).isFalse();
    }

    @Test
    void blankAndTooShortInputsAreNotDecomposed() {
        MultiHopDecomposer decomposer = decomposer(true);
        assertThat(decomposer.decompose(null).decomposed()).isFalse();
        assertThat(decomposer.decompose("   ").decomposed()).isFalse();
        assertThat(decomposer.decompose("甲；乙").decomposed()).isFalse();
    }
}
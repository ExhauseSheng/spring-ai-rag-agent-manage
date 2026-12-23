package com.example.ragagent.manage.admin.usage;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.usage.UsageGroupTruncator.Group;
import com.example.ragagent.manage.admin.usage.UsageGroupTruncator.Truncation;

/**
 * A1 截断纯函数 6 组精确单测 + 2 组防御 + 三条不变量。
 * 期望值全部按组长裁定的公式手算并写死，不许用“大致相等”。
 */
class UsageGroupTruncatorTest {

    private static final int LIMIT = 200;

    @Test
    void fiveRealPlusUnknown() {
        List<Group> all = real(5);
        all.add(unknown(new BigDecimal("1000"))); // 未知花费最高也必须末位
        Truncation t = UsageGroupTruncator.truncate(all, true, LIMIT);

        assertThat(t.groupCount()).isEqualTo(6);
        assertThat(t.truncated()).isFalse();
        assertThat(t.rows()).hasSize(6);
        assertThat(t.rows().get(5).key()).isEqualTo(UsageGroupTruncator.UNKNOWN_KEY);
        assertThat(t.rows()).noneMatch(g -> UsageGroupTruncator.OTHER_KEY.equals(g.key()));
        assertInvariants(all, t);
    }

    @Test
    void oneHundredNinetyNineRealPlusUnknown() {
        List<Group> all = real(199);
        all.add(unknown(new BigDecimal("1000")));
        Truncation t = UsageGroupTruncator.truncate(all, true, LIMIT);

        assertThat(t.groupCount()).isEqualTo(200);
        assertThat(t.truncated()).isFalse(); // 200 恰好不截断
        assertThat(t.rows()).hasSize(200);
        assertThat(t.rows().get(199).key()).isEqualTo(UsageGroupTruncator.UNKNOWN_KEY);
        assertThat(t.rows()).noneMatch(g -> UsageGroupTruncator.OTHER_KEY.equals(g.key()));
        assertInvariants(all, t);
    }

    @Test
    void twoHundredRealNoUnknown() {
        List<Group> all = real(200);
        Truncation t = UsageGroupTruncator.truncate(all, false, LIMIT);

        assertThat(t.groupCount()).isEqualTo(200);
        assertThat(t.truncated()).isFalse();
        assertThat(t.rows()).hasSize(200);
        assertThat(t.rows()).noneMatch(g -> UsageGroupTruncator.OTHER_KEY.equals(g.key()));
        assertInvariants(all, t);
    }

    @Test
    void twoHundredRealPlusUnknown() {
        List<Group> all = real(200);
        all.add(unknown(new BigDecimal("1000")));
        Truncation t = UsageGroupTruncator.truncate(all, true, LIMIT);

        assertThat(t.groupCount()).isEqualTo(201);
        assertThat(t.truncated()).isTrue();
        assertThat(t.rows()).hasSize(201);
        assertThat(t.rows().get(199).key()).isEqualTo(UsageGroupTruncator.UNKNOWN_KEY);
        Group other = t.rows().get(200);
        assertThat(other.key()).isEqualTo(UsageGroupTruncator.OTHER_KEY);
        assertThat(other.label()).isEqualTo("其他（1 个分组）");
        assertThat(other.costUsd()).isEqualByComparingTo(new BigDecimal("1"));
        assertInvariants(all, t);
    }

    @Test
    void twoHundredFiftyRealNoUnknown() {
        List<Group> all = real(250);
        Truncation t = UsageGroupTruncator.truncate(all, false, LIMIT);

        assertThat(t.groupCount()).isEqualTo(250);
        assertThat(t.truncated()).isTrue();
        assertThat(t.rows()).hasSize(201);
        assertThat(t.rows().get(0).key()).isEqualTo("u250");
        Group other = t.rows().get(200);
        assertThat(other.key()).isEqualTo(UsageGroupTruncator.OTHER_KEY);
        assertThat(other.label()).isEqualTo("其他（50 个分组）");
        assertThat(other.costUsd()).isEqualByComparingTo(new BigDecimal("1275")); // 1..50
        assertInvariants(all, t);
    }

    @Test
    void twoHundredFiftyRealPlusUnknownHighest() {
        List<Group> all = real(250);
        all.add(unknown(new BigDecimal("100000"))); // 未知最高，仍固定末位
        Truncation t = UsageGroupTruncator.truncate(all, true, LIMIT);

        assertThat(t.groupCount()).isEqualTo(251);
        assertThat(t.truncated()).isTrue();
        assertThat(t.rows()).hasSize(201);
        assertThat(t.rows().get(0).key()).isEqualTo("u250");
        // 真实前 199 = u250..u52；未知固定第 200 格
        assertThat(t.rows().get(199).key()).isEqualTo(UsageGroupTruncator.UNKNOWN_KEY);
        Group other = t.rows().get(200);
        assertThat(other.key()).isEqualTo(UsageGroupTruncator.OTHER_KEY);
        assertThat(other.label()).isEqualTo("其他（51 个分组）");
        assertThat(other.costUsd()).isEqualByComparingTo(new BigDecimal("1326")); // 1..51
        assertInvariants(all, t);
    }

    @Test
    void hasUnknownButMissingUnknownGroupThrows() {
        List<Group> all = real(5);
        assertThatThrownBy(() -> UsageGroupTruncator.truncate(all, true, LIMIT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hasUnknown=true");
    }

    @Test
    void unknownGroupWithoutFlagThrows() {
        List<Group> all = real(5);
        all.add(unknown(BigDecimal.ONE));
        assertThatThrownBy(() -> UsageGroupTruncator.truncate(all, false, LIMIT))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("hasUnknown=false");
    }

    /** 三条不变量：合计=行之和；groupCount=非 other 行+N；truncated ⇔ groupCount>limit。 */
    private static void assertInvariants(List<Group> all, Truncation t) {
        assertThat(t.groupCount()).isEqualTo(all.size());
        assertThat(t.truncated()).isEqualTo(all.size() > LIMIT);

        BigDecimal allCost = all.stream().map(Group::costUsd)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        BigDecimal rowCost = t.rows().stream().map(Group::costUsd)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        assertThat(rowCost).isEqualByComparingTo(allCost);

        int allQuestions = all.stream().mapToInt(Group::questionCount).sum();
        int rowQuestions = t.rows().stream().mapToInt(Group::questionCount).sum();
        assertThat(rowQuestions).isEqualTo(allQuestions);

        double allPrompt = all.stream().mapToDouble(Group::promptTokens).sum();
        double rowPrompt = t.rows().stream().mapToDouble(Group::promptTokens).sum();
        assertThat(rowPrompt).isEqualTo(allPrompt);

        long allLatency = all.stream().mapToLong(Group::latencyMsSum).sum();
        long rowLatency = t.rows().stream().mapToLong(Group::latencyMsSum).sum();
        assertThat(rowLatency).isEqualTo(allLatency);

        int nonOtherRows = (int) t.rows().stream()
                .filter(g -> !UsageGroupTruncator.OTHER_KEY.equals(g.key())).count();
        int merged = t.truncated() ? t.groupCount() - nonOtherRows : 0;
        assertThat(t.groupCount()).isEqualTo(nonOtherRows + merged);
    }

    private static List<Group> real(int count) {
        List<Group> groups = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            groups.add(new Group("u" + i, "用户" + i, null, "u" + i,
                    1, 10, 5, 2, BigDecimal.valueOf(i), 100L, 0));
        }
        return groups;
    }

    private static Group unknown(BigDecimal cost) {
        return new Group(UsageGroupTruncator.UNKNOWN_KEY, UsageGroupTruncator.UNKNOWN_LABEL,
                null, null, 1, 10, 5, 2, cost, 100L, 2);
    }
}
package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;

/**
 * 设计 §2：op 白名单 × 类型、filters 上限、列解析（精确/歧义/review）。
 */
class ToolFilterValidatorTest {

    private static final List<StoredColumn> COLUMNS = List.of(
            column(0, "班级", "TEXT", false),
            column(1, "金额", "MONEY", false),
            column(2, "数量", "NUMBER", false),
            column(3, "日期", "DATE", false),
            column(4, "时间", "DATETIME", false),
            column(5, "是否", "BOOL", false),
            column(6, "备注", "TEXT", true),
            column(7, "空列", "EMPTY", false));

    @Test
    void scalarOpsConvertByColumnType() {
        assertThat(resolve("班级", "eq", "一年级三班").value()).isEqualTo("一年级三班");
        assertThat(resolve("金额", "eq", "120.50").value())
                .isEqualTo(new BigDecimal("120.50"));
        assertThat(resolve("日期", "gte", "2024-03-01").value())
                .isEqualTo(LocalDate.parse("2024-03-01"));
        assertThat(resolve("时间", "lte", "2024-03-01T08:30:00").value())
                .isEqualTo(LocalDateTime.parse("2024-03-01T08:30:00"));
        assertThat(resolve("是否", "eq", "是").value()).isEqualTo(Boolean.TRUE);
        assertThat(resolve("是否", "ne", "0").value()).isEqualTo(Boolean.FALSE);
    }

    @Test
    void containsOnlyForTextWithWildcardsEscapedAtQueryLayer() {
        assertThat(resolve("班级", "contains", "三班").value()).isEqualTo("三班");
        assertThatThrownBy(() -> resolve("金额", "contains", "12"))
                .isInstanceOf(ToolValidationException.class)
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TYPE_MISMATCH);
        assertThatThrownBy(() -> resolve("班级", "contains", "  "))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void inAcceptsOneToTwentySameTypeValues() {
        assertThat(resolve("班级", "in", List.of("一年级三班", "一年级四班")).value())
                .isEqualTo(List.of("一年级三班", "一年级四班"));
        assertThat(resolve("金额", "in", List.of("1", "2.5")).value())
                .isEqualTo(List.of(new BigDecimal("1"), new BigDecimal("2.5")));
        assertThatThrownBy(() -> resolve("班级", "in", List.of()))
                .isInstanceOf(ToolValidationException.class);
        List<String> tooMany = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            tooMany.add("v" + i);
        }
        assertThatThrownBy(() -> resolve("班级", "in", tooMany))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void betweenRequiresExactlyTwoComparableValues() {
        assertThat(resolve("金额", "between", List.of("1", "10")).value())
                .isEqualTo(List.of(new BigDecimal("1"), new BigDecimal("10")));
        assertThatThrownBy(() -> resolve("金额", "between", List.of("1", "2", "3")))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> resolve("班级", "between", List.of("a", "b")))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void comparisonOpsRejectTextColumns() {
        assertThatThrownBy(() -> resolve("班级", "gt", "a"))
                .isInstanceOf(ToolValidationException.class)
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TYPE_MISMATCH);
        assertThat(resolve("数量", "gt", 10).value()).isEqualTo(BigDecimal.valueOf(10));
    }

    @Test
    void nullOpsIgnoreValue() {
        assertThat(resolve("班级", "is_null", null).op()).isEqualTo(ToolFilter.Op.IS_NULL);
        assertThat(resolve("班级", "not_null", "ignored").op())
                .isEqualTo(ToolFilter.Op.NOT_NULL);
    }

    @Test
    void filtersOverFiveRejectedWithStableCode() {
        List<ToolFilter> filters = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            filters.add(new ToolFilter("班级", "eq", "x"));
        }
        assertThatThrownBy(() -> ToolFilterValidator.validate(filters, COLUMNS))
                .isInstanceOf(ToolValidationException.class)
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.FILTER_LIMIT);
    }

    @Test
    void reviewAndEmptyColumnsAreNotUsable() {
        assertThatThrownBy(() -> resolve("备注", "eq", "x"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
        assertThatThrownBy(() -> resolve("空列", "eq", "x"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_USABLE);
    }

    @Test
    void missingAndAmbiguousColumnsRejected() {
        assertThatThrownBy(() -> resolve("不存在", "eq", "x"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_NOT_FOUND);
        List<StoredColumn> ambiguous = List.of(column(0, "金额", "MONEY", false),
                column(1, "金额", "NUMBER", false));
        assertThatThrownBy(() -> ToolFilterValidator.resolveColumn("金额", ambiguous))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.COLUMN_AMBIGUOUS);
    }

    @Test
    void illegalNumericDateAndBooleanRejected() {
        assertThatThrownBy(() -> resolve("金额", "eq", "abc"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TYPE_MISMATCH);
        assertThatThrownBy(() -> resolve("数量", "eq", "NaN"))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> resolve("日期", "eq", "2024/03/01"))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> resolve("是否", "eq", "maybe"))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> resolve("金额", "eq", "123456789012345678901234567890"))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void unknownOpRejectedBeforeAnySql() {
        assertThatThrownBy(() -> resolve("班级", "OR 1=1", "x"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);
        assertThatThrownBy(() -> resolve("班级", "like", "%a%"))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);
    }

    private static ToolFilterValidator.ResolvedFilter resolve(String column, String op,
                                                              Object value) {
        List<ToolFilterValidator.ResolvedFilter> filters = ToolFilterValidator.validate(
                List.of(new ToolFilter(column, op, value)), COLUMNS);
        assertThat(filters).hasSize(1);
        return filters.get(0);
    }

    static StoredColumn column(int index, String name, String type, boolean review) {
        return new StoredColumn(index, name, name, type, "DIM", review);
    }
}
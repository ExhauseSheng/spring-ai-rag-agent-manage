package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.example.ragagent.manage.admin.table.TableCardRepository.StoredColumn;

/**
 * 模型输入边界（设计 §2/§3.3）：表 id 字面量、结构键、列名/op/orderBy 的注入尝试。
 */
class ToolArgsAndInjectionTest {

    @Test
    void tableIdMustBePlainSnowflakeString() {
        assertThat(ToolArgs.tableId(ToolArgs.map("tableId", "123456789012345678")))
                .isEqualTo(123456789012345678L);
        for (String bad : List.of("-1", "1e3", " 1", "1.0", "", "12345678901234567890",
                "abc", "0000000000000000000001x")) {
            assertThatThrownBy(() -> ToolArgs.tableId(ToolArgs.map("tableId", bad)))
                    .as(bad)
                    .isInstanceOf(ToolValidationException.class);
        }
        assertThatThrownBy(() -> ToolArgs.tableId(ToolArgs.map("tableId", 123L)))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void columnsRequireOneToTwentyNames() {
        assertThat(ToolArgs.columns(ToolArgs.map("columns", List.of("班级", "姓名")), 1, 20))
                .containsExactly("班级", "姓名");
        assertThatThrownBy(() -> ToolArgs.columns(ToolArgs.map("columns", List.of()), 1, 20))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> ToolArgs.columns(ToolArgs.map("columns", "班级"), 1, 20))
                .isInstanceOf(ToolValidationException.class);
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 21; i++) {
            many.add("c" + i);
        }
        assertThatThrownBy(() -> ToolArgs.columns(ToolArgs.map("columns", many), 1, 20))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void filtersOnlyAllowColumnOpValueKeys() {
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("column", "班级");
        extra.put("op", "eq");
        extra.put("value", "x");
        extra.put("sql", "1=1");
        assertThatThrownBy(() -> ToolArgs.filters(ToolArgs.map("filters", List.of(extra)), 5))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.INVALID_ARGUMENT);

        List<Map<String, Object>> six = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            six.add(ToolArgs.map("column", "班级", "op", "eq", "value", "x"));
        }
        assertThatThrownBy(() -> ToolArgs.filters(ToolArgs.map("filters", six), 5))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.FILTER_LIMIT);

        assertThatThrownBy(() -> ToolArgs.filters(
                ToolArgs.map("filters", List.of(ToolArgs.map("op", "eq"))), 5))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void orderByRejectsFragmentsAndUnknownDirections() {
        assertThat(ToolArgs.orderBy(ToolArgs.map("orderBy",
                ToolArgs.map("column", "金额")), "desc").dir()).isEqualTo("desc");
        assertThat(ToolArgs.orderBy(ToolArgs.map("orderBy",
                ToolArgs.map("column", "金额", "dir", "asc")), "desc").dir()).isEqualTo("asc");
        for (Object dir : List.of("asc; DROP TABLE document_table", "ASC", "", 1)) {
            assertThatThrownBy(() -> ToolArgs.orderBy(ToolArgs.map("orderBy",
                    ToolArgs.map("column", "金额", "dir", dir)), "desc"))
                    .as(String.valueOf(dir))
                    .isInstanceOf(ToolValidationException.class);
        }
        assertThatThrownBy(() -> ToolArgs.orderBy(ToolArgs.map("orderBy",
                ToolArgs.map("column", "金额", "raw", "amount DESC")), "desc"))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void injectionLookingColumnNamesNeverBecomeSql() {
        List<StoredColumn> columns = List.of(ToolFilterValidatorTest.column(0, "金额", "MONEY",
                false));
        for (String name : List.of("1=1", "金额) DESC --", "金额' OR '1'='1",
                "amount;DROP TABLE document_table", "(SELECT 1)")) {
            assertThatThrownBy(() -> ToolFilterValidator.resolveColumn(name, columns))
                    .as(name)
                    .extracting(e -> ((ToolValidationException) e).code())
                    .isEqualTo(ToolErrorCode.COLUMN_NOT_FOUND);
        }
        assertThatThrownBy(() -> ToolFilterValidator.validate(
                List.of(new ToolFilter("金额", "between", List.of("1 OR 1=1", "2"))), columns))
                .extracting(e -> ((ToolValidationException) e).code())
                .isEqualTo(ToolErrorCode.TYPE_MISMATCH);
    }

    @Test
    void lookupValueMustBeScalar() {
        assertThat(ToolArgs.scalar(ToolArgs.map("value", "003"), "value")).isEqualTo("003");
        assertThat(ToolArgs.scalar(ToolArgs.map("value", 3), "value")).isEqualTo(3);
        assertThat(ToolArgs.scalar(ToolArgs.map("value", true), "value")).isEqualTo(true);
        assertThatThrownBy(() -> ToolArgs.scalar(ToolArgs.map("value", null), "value"))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> ToolArgs.scalar(ToolArgs.map("value", List.of("a")), "value"))
                .isInstanceOf(ToolValidationException.class);
        assertThatThrownBy(() -> ToolArgs.scalar(ToolArgs.map("value",
                ToolArgs.map("k", "v")), "value"))
                .isInstanceOf(ToolValidationException.class);
    }

    @Test
    void intArgRejectsFractionsStringsAndOutOfRange() {
        assertThat(ToolArgs.intArg(ToolArgs.map("limit", 20), "limit", 1, 50, 5))
                .isEqualTo(20);
        assertThat(ToolArgs.intArg(ToolArgs.map("limit", "7"), "limit", 1, 50, 5))
                .isEqualTo(7);
        assertThat(ToolArgs.intArg(ToolArgs.map("nothing", 1), "limit", 1, 50, 5))
                .isEqualTo(5);
        for (Object bad : List.of(1.5, "1.5", "abc", 0, 51, "-1", true)) {
            assertThatThrownBy(() -> ToolArgs.intArg(ToolArgs.map("limit", bad), "limit",
                    1, 50, 5))
                    .as(String.valueOf(bad))
                    .isInstanceOf(ToolValidationException.class);
        }
    }
}
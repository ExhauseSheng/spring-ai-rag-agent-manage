package com.example.ragagent.manage.admin.table.tool;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.annotation.Tool;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * 设计 §1 契约：9 工具 schema 严格性、上限、注册开关、`-parameters` 可用性。
 */
class ToolSchemasAndRegistryTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void s2DefaultsAreCompactSingleRoundAndB6FallbackCapable() {
        TableToolProperties props = new TableToolProperties();
        assertThat(props.getSchemaProfile()).isEqualTo("compact");
        assertThat(props.isSingleRound()).isTrue();
        assertThat(props.isPreDiscover()).isTrue();
        assertThat(props.isStage1Thinking()).isFalse();
        assertThat(props.isSubsetByIntent()).isFalse();
        assertThat(props.getStage2MaxChars()).isEqualTo(12_000);
        assertThat(props.getStage1SingleRoundMaxTokens()).isEqualTo(160);
        assertThat(props.isStage2NonRefusal()).isTrue();
        assertThat(props.getStage1MaxTokens()).isEqualTo(300);
        assertThat(props.getStage1MaxRounds()).isEqualTo(2);
    }

    @Test
    void defaultRegistryExposesEightTableToolsAndHidesSearchKb() {
        TableToolProperties props = new TableToolProperties();
        ToolRegistry registry = new ToolRegistry(props);

        assertThat(registry.names()).containsExactly(
                ToolRegistry.SEARCH_TABLES, ToolRegistry.GET_TABLE_SCHEMA,
                ToolRegistry.GET_TABLE_ROWS, ToolRegistry.COUNT_TABLE_ROWS,
                ToolRegistry.AGGREGATE_TABLE, ToolRegistry.DISTINCT_VALUES,
                ToolRegistry.LOOKUP_ROW, ToolRegistry.RANK_ROWS);
        assertThat(registry.isRegistered(ToolRegistry.SEARCH_KB)).isFalse();
        assertThat(registry.spec(ToolRegistry.SEARCH_KB)).isNull();
    }

    @Test
    void searchKbOnlyRegisteredWhenIndependentSwitchOn() {
        TableToolProperties off = new TableToolProperties();
        ToolRegistry offRegistry = new ToolRegistry(off);
        assertThat(offRegistry.names()).hasSize(8);
        assertThat(offRegistry.isRegistered(ToolRegistry.SEARCH_KB)).isFalse();
        assertThat(offRegistry.spec(ToolRegistry.SEARCH_KB)).isNull();

        TableToolProperties on = new TableToolProperties();
        on.setSearchKbEnabled(true);
        on.setSchemaProfile("full");
        ToolRegistry onRegistry = new ToolRegistry(on);
        assertThat(onRegistry.names()).hasSize(9);
        assertThat(onRegistry.spec(ToolRegistry.SEARCH_KB).parametersJson())
                .isEqualTo(ToolSchemas.SEARCH_KB);
    }

    /** P2-3：注册表 schema 必须逐字符等于 ToolSchemas（唯一真源），不经过 @Tool 反射。 */
    @Test
    void registeredSchemaJsonIsExactlyTheDesignConstants() {
        TableToolProperties full = new TableToolProperties();
        full.setSchemaProfile("full");
        ToolRegistry registry = new ToolRegistry(full);
        assertThat(registry.spec(ToolRegistry.SEARCH_TABLES).parametersJson())
                .isEqualTo(ToolSchemas.SEARCH_TABLES);
        assertThat(registry.spec(ToolRegistry.GET_TABLE_SCHEMA).parametersJson())
                .isEqualTo(ToolSchemas.GET_TABLE_SCHEMA);
        assertThat(registry.spec(ToolRegistry.GET_TABLE_ROWS).parametersJson())
                .isEqualTo(ToolSchemas.GET_TABLE_ROWS);
        assertThat(registry.spec(ToolRegistry.COUNT_TABLE_ROWS).parametersJson())
                .isEqualTo(ToolSchemas.COUNT_TABLE_ROWS);
        assertThat(registry.spec(ToolRegistry.AGGREGATE_TABLE).parametersJson())
                .isEqualTo(ToolSchemas.AGGREGATE_TABLE);
        assertThat(registry.spec(ToolRegistry.DISTINCT_VALUES).parametersJson())
                .isEqualTo(ToolSchemas.DISTINCT_VALUES);
        assertThat(registry.spec(ToolRegistry.LOOKUP_ROW).parametersJson())
                .isEqualTo(ToolSchemas.LOOKUP_ROW);
        assertThat(registry.spec(ToolRegistry.RANK_ROWS).parametersJson())
                .isEqualTo(ToolSchemas.RANK_ROWS);
    }

    @Test
    void everySchemaIsStrictObjectWithRequiredFields() throws Exception {
        TableToolProperties full = new TableToolProperties();
        full.setSchemaProfile("full");
        ToolRegistry registry = new ToolRegistry(full);
        assertThat(registry.specs()).hasSize(8);
        for (ToolSpec spec : registry.specs()) {
            JsonNode root = mapper.readTree(spec.parametersJson());
            assertThat(root.path("type").asString()).as(spec.name()).isEqualTo("object");
            assertThat(root.path("additionalProperties").asBoolean()).as(spec.name()).isFalse();
            assertThat(root.path("required").isArray()).as(spec.name()).isTrue();
            assertThat(root.path("required")).as(spec.name()).isNotEmpty();
            assertThat(spec.description()).isNotBlank();
        }
    }

    @Test
    void compactProfileCutsSchemaTokensAndKeepsValidationAnchors() throws Exception {
        ToolRegistry registry = new ToolRegistry(new TableToolProperties());
        int chars = 0;
        for (ToolSpec spec : registry.specs()) {
            String json = spec.parametersJson();
            chars += json.length();
            JsonNode root = mapper.readTree(json);
            assertThat(root.path("type").asString()).as(spec.name()).isEqualTo("object");
            assertThat(root.path("required")).as(spec.name()).isNotEmpty();
            assertThat(json).as(spec.name())
                    .doesNotContain("minLength", "maxLength", "minimum", "maximum",
                            "default", "minItems", "maxItems");
        }
        int estimatedTokens = (int) Math.ceil(chars * 1509.0 / 5350.0);
        assertThat(estimatedTokens).as("compact 8 工具 token 估算（按设计 §1 GPT-4 比率，chars="
                + chars + "）").isLessThanOrEqualTo(700);

        JsonNode rows = mapper.readTree(ToolSchemas.parametersFor(ToolRegistry.GET_TABLE_ROWS,
                SchemaProfile.COMPACT));
        assertThat(rows.path("required").toString()).contains("tableId", "columns");
        assertThat(rows.path("properties").has("orderBy")).isFalse();
        assertThat(rows.path("properties").has("limit")).isFalse();
        assertThat(mapper.readTree(ToolSchemas.FILTER).path("properties").path("op")
                .path("enum")).hasSize(11);
    }

    @Test
    void tableIdIsSnowflakeStringNotNumber() throws Exception {
        JsonNode root = mapper.readTree(ToolSchemas.GET_TABLE_SCHEMA);
        JsonNode tableId = root.path("properties").path("tableId");
        assertThat(tableId.path("type").asString()).isEqualTo("string");
        assertThat(tableId.path("pattern").asString()).isEqualTo("^[0-9]{1,19}$");
    }

    @Test
    void rowToolLimitsMatchDesign() throws Exception {
        JsonNode rows = mapper.readTree(ToolSchemas.GET_TABLE_ROWS).path("properties");
        assertThat(rows.path("limit").path("maximum").asInt()).isEqualTo(50);
        assertThat(rows.path("limit").path("default").asInt()).isEqualTo(20);
        assertThat(rows.path("offset").path("maximum").asInt()).isEqualTo(1000);
        assertThat(rows.path("columns").path("maxItems").asInt()).isEqualTo(20);
        assertThat(rows.path("columns").path("minItems").asInt()).isEqualTo(1);
        assertThat(rows.path("filters").path("maxItems").asInt()).isEqualTo(5);
        assertThat(rows.path("orderBy").path("properties").path("dir").path("enum"))
                .hasSize(2);

        JsonNode lookup = mapper.readTree(ToolSchemas.LOOKUP_ROW);
        assertThat(lookup.path("properties").path("limit").path("maximum").asInt())
                .isEqualTo(5);
        assertThat(lookup.path("required").toString())
                .contains("tableId", "column", "value", "columns");

        JsonNode aggregate = mapper.readTree(ToolSchemas.AGGREGATE_TABLE)
                .path("properties");
        assertThat(aggregate.path("groupBy").path("maxItems").asInt()).isEqualTo(2);
        assertThat(aggregate.path("metric").path("enum")).hasSize(5);

        JsonNode distinct = mapper.readTree(ToolSchemas.DISTINCT_VALUES)
                .path("properties");
        assertThat(distinct.path("limit").path("maximum").asInt()).isEqualTo(200);

        JsonNode rank = mapper.readTree(ToolSchemas.RANK_ROWS).path("properties");
        assertThat(rank.path("orderBy").path("properties").path("dir").path("default")
                .asString()).isEqualTo("desc");
    }

    @Test
    void filterSchemaHasWhitelistOpsAndNoAdditionalProperties() throws Exception {
        JsonNode filter = mapper.readTree(ToolSchemas.FILTER);
        assertThat(filter.path("additionalProperties").asBoolean()).isFalse();
        List<String> ops = new java.util.ArrayList<>();
        filter.path("properties").path("op").path("enum").forEach(node -> ops.add(node.asString()));
        assertThat(ops).containsExactly("eq", "ne", "contains", "in", "gt", "gte", "lt",
                "lte", "between", "is_null", "not_null");
        assertThat(filter.path("properties").path("value").path("oneOf")).hasSize(6);
    }

    @Test
    void toolMethodsKeepParameterNamesForReflection() {
        Method[] methods = TableTools.class.getDeclaredMethods();
        int toolMethods = 0;
        for (Method method : methods) {
            if (!method.isAnnotationPresent(Tool.class)) {
                continue;
            }
            toolMethods++;
            for (Parameter parameter : method.getParameters()) {
                assertThat(parameter.isNamePresent())
                        .as(method.getName() + " 的编译期参数名缺失（-parameters）")
                        .isTrue();
            }
        }
        assertThat(toolMethods).isEqualTo(9);
    }
}
package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Builder;
import lombok.Data;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ToolSchemaGenerator} 的反射翻译规则测试
 * <p>
 * 这套规则是 LLM function calling 的输入契约，出错不会抛异常，只会让模型收到
 * 错误的参数描述后持续传错参——属于难以定位的静默故障。此前它内嵌在
 * ToolRegistry 里且没有任何断言级覆盖（同名的 StrReplaceFileSchemaTest 其实是
 * 一个只打印不断言的 main 方法），拆分时正是靠这批用例兜住行为等价。
 * <p>
 * 用例使用自带的 fixture 而非真实工具的参数类，避免工具参数演进时测试跟着漂移。
 */
class ToolSchemaGeneratorTest {

    private ToolSchemaGenerator generator;

    @BeforeEach
    void setUp() {
        generator = new ToolSchemaGenerator(new ObjectMapper());
    }

    @Test
    void shouldEmitFunctionEnvelopeWithNameAndDescription() {
        JsonNode schema = generator.generateToolSchema(new FixtureTool());

        assertEquals("function", schema.get("type").asText());
        assertEquals("FixtureTool", schema.at("/function/name").asText());
        assertEquals("fixture description", schema.at("/function/description").asText());
        assertEquals("object", schema.at("/function/parameters/type").asText());
    }

    @Test
    void shouldMapJavaPrimitivesToJsonTypes() {
        JsonNode props = properties();

        assertEquals("string", props.at("/text/type").asText());
        assertEquals("integer", props.at("/count/type").asText());
        assertEquals("integer", props.at("/bigCount/type").asText());
        assertEquals("boolean", props.at("/flag/type").asText());
        assertEquals("number", props.at("/ratio/type").asText());
    }

    @Test
    void shouldHonourJsonPropertyRenameAndDescription() {
        JsonNode props = properties();

        assertTrue(props.has("renamed_field"),
                "@JsonProperty 指定的名字应作为 schema 属性名");
        assertFalse(props.has("originalField"),
                "重命名后不应再暴露 Java 字段名");
        assertEquals("字段说明", props.at("/renamed_field/description").asText());
    }

    /**
     * List 的泛型必须被解析出来：退化成 items:{type:string} 会让模型
     * 把对象数组当字符串数组传。
     */
    @Test
    void shouldResolveListGenericIntoItemsSchema() {
        JsonNode nested = properties().get("nested");

        assertEquals("array", nested.get("type").asText());
        assertEquals("object", nested.at("/items/type").asText());
        assertTrue(nested.at("/items/properties").has("old"),
                "嵌套对象的字段应被展开");
        assertTrue(nested.at("/items/properties").has("replaceAll"));
    }

    @Test
    void shouldFallBackToStringItemsForRawList() {
        JsonNode rawList = properties().get("rawList");

        assertEquals("array", rawList.get("type").asText());
        assertEquals("string", rawList.at("/items/type").asText(),
                "无泛型信息时应退化为 string items");
    }

    @Test
    void shouldRenderEnumAsStringWithAllowedValues() {
        JsonNode mode = properties().get("mode");

        assertEquals("string", mode.get("type").asText());

        JsonNode enumNode = mode.get("enum");
        assertEquals(2, enumNode.size(), "应列出全部枚举值");
        assertEquals("FAST", enumNode.get(0).asText());
        assertEquals("SAFE", enumNode.get(1).asText());
    }

    /**
     * &#64;Builder.Default 是 SOURCE 保留注解，反射读不到，必须靠探测 Lombok
     * 生成的 {@code $default$<field>()} 方法来判断——否则所有字段都会被误标必填，
     * 模型会被迫为可选参数编造取值。
     */
    @Test
    void builderDefaultFieldsShouldNotBeRequired() {
        JsonNode required = generator.generateToolSchema(new FixtureTool())
                .at("/function/parameters/required");

        assertTrue(contains(required, "text"), "无默认值的字段应为必填");
        assertFalse(contains(required, "flag"),
                "@Builder.Default 字段不应被标为必填");
    }

    @Test
    void customParametersSchemaShouldOverrideReflection() {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode custom = mapper.createObjectNode().put("type", "object").put("marker", "mcp");

        JsonNode schema = generator.generateToolSchema(new FixtureTool() {
            @Override
            public JsonNode getCustomParametersSchema() {
                return custom;
            }
        });

        assertEquals("mcp", schema.at("/function/parameters/marker").asText(),
                "MCP 工具自带 inputSchema 时应直接采用，不走反射");
    }

    // ==================== 辅助 ====================

    private JsonNode properties() {
        return generator.generateToolSchema(new FixtureTool())
                .at("/function/parameters/properties");
    }

    private boolean contains(JsonNode arrayNode, String value) {
        for (JsonNode node : arrayNode) {
            if (value.equals(node.asText())) {
                return true;
            }
        }
        return false;
    }

    // ==================== Fixture ====================

    enum Mode {
        FAST, SAFE
    }

    @Data
    @Builder
    static class NestedEdit {
        @JsonProperty("old")
        private String old;
        @Builder.Default
        private boolean replaceAll = false;
    }

    @Data
    @Builder
    static class FixtureParams {
        private String text;
        private int count;
        private Long bigCount;
        @Builder.Default
        private boolean flag = true;
        private double ratio;

        @JsonProperty("renamed_field")
        @JsonPropertyDescription("字段说明")
        private String originalField;

        private List<NestedEdit> nested;
        @SuppressWarnings("rawtypes")
        private List rawList;
        private Mode mode;
    }

    static class FixtureTool extends AbstractTool<FixtureParams> {
        FixtureTool() {
            super("FixtureTool", "fixture description", FixtureParams.class);
        }

        @Override
        public Mono<ToolResult> execute(FixtureParams params) {
            return Mono.just(ToolResult.ok("ok", "ok"));
        }
    }
}

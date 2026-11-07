package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.leavesfly.jimi.tool.core.file.StrReplaceFile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * StrReplaceFile 工具 Schema 测试
 * <p>
 * 同时守住 {@link ToolRegistry#getToolSchemas(java.util.List)} 到
 * {@link ToolSchemaGenerator} 的委托链路：Schema 生成从注册表里拆出去之后，
 * 若委托没接好，工具描述会整体失效，而这不会抛任何异常。
 */
class StrReplaceFileSchemaTest {

    @Test
    void registryShouldExposeStrReplaceFileSchemaThroughGenerator() {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.register(new StrReplaceFile());

        JsonNode schema = registry.getToolSchemas(null).get(0);

        assertEquals("function", schema.get("type").asText());
        assertEquals("StrReplaceFile", schema.at("/function/name").asText());

        JsonNode properties = schema.at("/function/parameters/properties");
        assertNotNull(properties, "参数 schema 不应为空——为空说明委托链路断了");
        assertEquals("string", properties.at("/path/type").asText());
        assertEquals("string", properties.at("/old_str/type").asText());
        assertEquals("string", properties.at("/new_str/type").asText());

        assertTrue(properties.at("/path/description").asText().length() > 0,
                "@JsonPropertyDescription 应被带入 schema，否则模型缺少填参依据");
    }

    @Test
    void requiredShouldExcludeFieldsWithBuilderDefault() {
        ToolRegistry registry = new ToolRegistry(new ObjectMapper());
        registry.register(new StrReplaceFile());

        JsonNode required = registry.getToolSchemas(null).get(0)
                .at("/function/parameters/required");

        assertTrue(contains(required, "path"), "path 无默认值，应为必填");
        assertTrue(contains(required, "old_str"), "old_str 无默认值，应为必填");
    }

    private boolean contains(JsonNode arrayNode, String value) {
        for (JsonNode node : arrayNode) {
            if (value.equals(node.asText())) {
                return true;
            }
        }
        return false;
    }
}

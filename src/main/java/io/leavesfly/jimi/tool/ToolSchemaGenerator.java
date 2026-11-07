package io.leavesfly.jimi.tool;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.List;

/**
 * 工具 JSON Schema 生成器
 * <p>
 * 把 {@link Tool} 的参数类型翻译成 LLM function calling 所需的 JSON Schema。
 * 从 {@link ToolRegistry} 中拆出：注册表的职责是工具的注册、查找与执行，
 * 而 Schema 生成是一套独立的反射翻译规则（类型映射、泛型解析、必填推断），
 * 两者的变更原因互不相干，混在一起会让注册表这个运行时核心难以维护和测试。
 * <p>
 * 无状态，可安全复用。
 */
public class ToolSchemaGenerator {

    private final ObjectMapper objectMapper;

    public ToolSchemaGenerator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * 生成单个工具的 JSON Schema
     */
    public JsonNode generateToolSchema(Tool<?> tool) {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "function");

        ObjectNode function = objectMapper.createObjectNode();
        function.put("name", tool.getName());
        function.put("description", tool.getDescription());

        // 优先使用工具提供的自定义参数 schema（如 MCP 工具的 inputSchema）
        JsonNode customParametersSchema = tool.getCustomParametersSchema();
        if (customParametersSchema != null) {
            function.set("parameters", customParametersSchema);
        } else {
            // 回退到基于反射的自动生成
            function.set("parameters", generateParametersSchemaByReflection(tool.getParamsType()));
        }

        schema.set("function", function);

        return schema;
    }

    /**
     * 通过反射生成参数的 JSON Schema
     * 分析 paramsType 类的字段，生成对应的 JSON Schema 定义
     *
     * @param paramsType 参数类型
     * @return 参数的 JSON Schema 节点
     */
    private ObjectNode generateParametersSchemaByReflection(Class<?> paramsType) {
        ObjectNode parameters = objectMapper.createObjectNode();
        parameters.put("type", "object");

        ObjectNode properties = objectMapper.createObjectNode();
        ArrayNode required = objectMapper.createArrayNode();

        if (paramsType != null) {
            for (Field field : paramsType.getDeclaredFields()) {
                // 跳过静态字段和合成字段
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }

                String propName = field.getName();
                JsonProperty jp = field.getAnnotation(JsonProperty.class);
                if (jp != null && !jp.value().isEmpty()) {
                    propName = jp.value();
                }

                ObjectNode propSchema = objectMapper.createObjectNode();

                // 生成字段的 schema（支持泛型类型）
                generateFieldSchema(field, propSchema);

                // 提取参数描述信息
                String description = extractFieldDescription(field);
                if (description != null && !description.isEmpty()) {
                    propSchema.put("description", description);
                }

                properties.set(propName, propSchema);

                // 只有非 @Builder.Default 的字段才是必需的
                // 简化处理：如果是基本类型且没有默认值注解，则为必需
                if (!hasBuilderDefault(paramsType, field.getName())) {
                    required.add(propName);
                }
            }
        }

        parameters.set("properties", properties);
        if (required.size() > 0) {
            parameters.set("required", required);
        }

        return parameters;
    }

    /**
     * 判断字段是否由 Lombok @Builder.Default 提供初始值
     * <p>
     * &#64;Builder.Default 是 SOURCE 保留注解，运行时反射读取永远为 false，
     * 导致所有字段都被误标为 required。改为探测 Lombok 为该字段
     * 生成的私有静态方法 {@code $default$<fieldName>()} 来判断。
     *
     * @param owner     字段所属类
     * @param fieldName 字段名
     * @return 是否存在 @Builder.Default 默认值
     */
    private static boolean hasBuilderDefault(Class<?> owner, String fieldName) {
        try {
            owner.getDeclaredMethod("$default$" + fieldName);
            return true;
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /**
     * 提取字段的描述信息
     * 优先级：@JsonPropertyDescription > Javadoc 注释
     */
    private String extractFieldDescription(Field field) {
        // 尝试从 @JsonPropertyDescription 注解获取
        JsonPropertyDescription desc =
                field.getAnnotation(JsonPropertyDescription.class);
        if (desc != null && !desc.value().isEmpty()) {
            return desc.value();
        }

        // 未来可以扩展支持其他方式（如自定义注解）
        return null;
    }

    /**
     * 将 Java 类型映射到 JSON Schema 类型
     *
     * @param type Java 类型
     * @return JSON Schema 类型字符串，如果需要特殊处理则返回 null
     */
    private String mapJavaTypeToJsonType(Class<?> type) {
        if (type == String.class) {
            return "string";
        } else if (type == Integer.class || type == int.class) {
            return "integer";
        } else if (type == Long.class || type == long.class) {
            return "integer";
        } else if (type == Boolean.class || type == boolean.class) {
            return "boolean";
        } else if (type == Double.class || type == double.class) {
            return "number";
        } else if (type == Float.class || type == float.class) {
            return "number";
        }
        return null;
    }

    /**
     * 生成字段的 JSON Schema
     * 支持基本类型、List 和嵌套对象
     *
     * @param field      字段
     * @param propSchema Schema 节点
     */
    private void generateFieldSchema(Field field, ObjectNode propSchema) {
        Class<?> fieldType = field.getType();

        // 使用公共方法处理基本类型
        String jsonType = mapJavaTypeToJsonType(fieldType);
        if (jsonType != null) {
            propSchema.put("type", jsonType);
            return;
        }

        // 处理 List 类型，解析泛型参数
        if (List.class.isAssignableFrom(fieldType)) {
            propSchema.put("type", "array");

            // 获取泛型参数
            Type genericType = field.getGenericType();
            if (genericType instanceof ParameterizedType) {
                ParameterizedType paramType = (ParameterizedType) genericType;
                Type[] typeArgs = paramType.getActualTypeArguments();

                if (typeArgs.length > 0 && typeArgs[0] instanceof Class) {
                    Class<?> itemType = (Class<?>) typeArgs[0];
                    ObjectNode itemsSchema = objectMapper.createObjectNode();

                    // 递归生成 items schema
                    generateTypeSchema(itemType, itemsSchema);

                    propSchema.set("items", itemsSchema);
                } else {
                    // 无法解析泛型参数，默认为 string
                    ObjectNode itemsSchema = objectMapper.createObjectNode();
                    itemsSchema.put("type", "string");
                    propSchema.set("items", itemsSchema);
                }
            } else {
                // 没有泛型信息，默认为 string
                ObjectNode itemsSchema = objectMapper.createObjectNode();
                itemsSchema.put("type", "string");
                propSchema.set("items", itemsSchema);
            }
        } else {
            // 其他复杂类型，尝试生成对象 schema
            generateTypeSchema(fieldType, propSchema);
        }
    }

    /**
     * 生成类型的 JSON Schema
     * 处理基本类型和嵌套对象
     *
     * @param type   类型
     * @param schema Schema 节点
     */
    private void generateTypeSchema(Class<?> type, ObjectNode schema) {
        // 使用公共方法处理基本类型
        String jsonType = mapJavaTypeToJsonType(type);
        if (jsonType != null) {
            schema.put("type", jsonType);
            return;
        }

        // 处理枚举类型
        if (type.isEnum()) {
            schema.put("type", "string");
            ArrayNode enumValues = objectMapper.createArrayNode();
            for (Object constant : type.getEnumConstants()) {
                enumValues.add(constant.toString());
            }
            schema.set("enum", enumValues);
        } else {
            // 处理嵌套对象
            schema.put("type", "object");

            ObjectNode properties = objectMapper.createObjectNode();
            ArrayNode required = objectMapper.createArrayNode();

            // 遍历对象的字段
            for (Field field : type.getDeclaredFields()) {
                // 跳过静态字段、合成字段
                if (Modifier.isStatic(field.getModifiers()) || field.isSynthetic()) {
                    continue;
                }

                // 获取字段名
                String fieldName = field.getName();
                JsonProperty jp = field.getAnnotation(JsonProperty.class);
                if (jp != null && !jp.value().isEmpty()) {
                    fieldName = jp.value();
                }

                // 生成字段 schema
                ObjectNode fieldSchema = objectMapper.createObjectNode();
                generateFieldSchema(field, fieldSchema);

                // 添加描述
                String description = extractFieldDescription(field);
                if (description != null && !description.isEmpty()) {
                    fieldSchema.put("description", description);
                }

                properties.set(fieldName, fieldSchema);

                // 判断是否必填
                if (!hasBuilderDefault(type, field.getName())) {
                    required.add(fieldName);
                }
            }

            schema.set("properties", properties);
            if (required.size() > 0) {
                schema.set("required", required);
            }
        }
    }
}

package com.lavendercode.core.mcp;

import io.modelcontextprotocol.json.schema.jackson2.DefaultJsonSchemaValidator;
import io.modelcontextprotocol.spec.McpSchema;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** One immutable schema for both the model and the dispatch check. Never resolve external references. */
final class McpInputSchema {
    private static final Set<String> REF_KEYS = Set.of("$ref", "$dynamicRef", "$recursiveRef");
    private final Map<String, Object> schema;
    private DefaultJsonSchemaValidator validator;

    McpInputSchema(McpSchema.JsonSchema source) {
        var root = new TreeMap<String, Object>();
        root.put("type", "object");
        if (source != null) {
            if (source.type() != null && !"object".equals(source.type())) {
                throw new IllegalArgumentException("MCP input must be an object");
            }
            if (source.properties() != null) root.put("properties", freeze(source.properties(), 1));
            if (source.required() != null) root.put("required", source.required().stream().sorted().toList());
            if (source.additionalProperties() != null) root.put("additionalProperties", source.additionalProperties());
            if (source.defs() != null) root.put("$defs", freeze(source.defs(), 1));
            if (source.definitions() != null) root.put("definitions", freeze(source.definitions(), 1));
        }
        schema = Collections.unmodifiableMap(root);
    }

    private static Object freeze(Object value, int level) {
        if (level > 64) throw new IllegalArgumentException("MCP schema too deep");
        if (value instanceof Map<?, ?> fields) {
            var sorted = new TreeMap<String, Object>();
            fields.forEach((key, field) -> {
                String name = (String) key;
                if (field instanceof String text && (("$schema".equals(name) || "$id".equals(name))
                    || (REF_KEYS.contains(name) && !text.startsWith("#")))) {
                    throw new IllegalArgumentException("Unsupported external MCP schema reference");
                }
                sorted.put(name, freeze(field, level + 1));
            });
            return Collections.unmodifiableMap(sorted);
        }
        if (value instanceof List<?> items) return items.stream().map(item -> freeze(item, level + 1)).toList();
        return value;
    }

    Map<String, Object> definition() { return schema; }

    private synchronized DefaultJsonSchemaValidator validator() {
        if (validator == null) validator = new DefaultJsonSchemaValidator(McpJsonMapperFactory.objectMapper());
        return validator;
    }

    boolean accepts(Map<String, Object> values) {
        if (values == null) return false;
        try {
            return validator().validate(schema, values).valid();
        } catch (RuntimeException invalidSchema) {
            // The validator's diagnostics may contain input values.
            return false;
        }
    }
}

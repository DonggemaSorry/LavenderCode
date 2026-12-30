package com.lavendercode.core.tool;

import java.util.LinkedHashMap;
import java.util.TreeMap;
import java.util.List;
import java.util.Map;

public record ToolParameterSchema(String type, Map<String, PropertyDef> properties, List<String> required) {
    public record PropertyDef(String type, String description, List<String> enumValues, PropertyDef items) {}

    public Map<String, Object> asMap() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("type", type);

        Map<String, Object> props = new TreeMap<>();
        for (var entry : properties.entrySet()) {
            Map<String, Object> propDef = new LinkedHashMap<>();
            propDef.put("type", entry.getValue().type());
            propDef.put("description", entry.getValue().description());
            if (entry.getValue().items() != null) {
                propDef.put("items", Map.of("type", entry.getValue().items().type()));
            }
            if (entry.getValue().enumValues() != null && !entry.getValue().enumValues().isEmpty()) {
                propDef.put("enum", entry.getValue().enumValues());
            }
            props.put(entry.getKey(), propDef);
        }
        params.put("properties", props);
        if (required != null && !required.isEmpty()) {
            params.put("required", required.stream().sorted().toList());
        }
        return params;
    }
}

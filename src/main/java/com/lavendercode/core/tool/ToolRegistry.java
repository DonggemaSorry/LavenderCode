package com.lavendercode.core.tool;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

public class ToolRegistry {
    private static final Map<String, Tool> tools = new ConcurrentHashMap<>();
    private static volatile Predicate<String> filter = null;

    public static void register(Tool tool) {
        tools.put(tool.name(), tool);
    }

    public static boolean registerIfAbsent(Tool tool) {
        return tools.putIfAbsent(tool.name(), tool) == null;
    }

    public static void unregister(Tool owner) {
        tools.remove(owner.name(), owner);
    }

    public static void unregister(String name) {
        tools.remove(name);
    }

    public static Tool get(String name) {
        return tools.get(name);
    }

    public static boolean has(String name) {
        return tools.containsKey(name);
    }

    public static int size() {
        return tools.size();
    }

    public static void clear() {
        tools.clear();
    }

    public static void setFilter(Predicate<String> filter) {
        ToolRegistry.filter = filter;
    }

    public static void clearFilter() {
        ToolRegistry.filter = null;
    }

    public static List<ToolDefinition> export() {
        return export(false);
    }

    public static List<ToolDefinition> exportReadOnly() {
        return export(true);
    }

    private static List<ToolDefinition> export(boolean readOnly) {
        Predicate<String> current = filter;
        List<ToolDefinition> defs = new ArrayList<>();
        for (Tool tool : tools.values()) {
            if (current != null && !current.test(tool.name())) continue;
            if (!readOnly || tool.isReadOnly()) defs.add(new ToolDefinition(tool.name(), tool.description(), tool.inputSchema()));
        }
        // Keep the prompt prefix stable even if MCP servers finish connecting in different orders.
        defs.sort(Comparator.comparing(ToolDefinition::name));
        return defs;
    }
}

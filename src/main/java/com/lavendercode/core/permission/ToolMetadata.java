package com.lavendercode.core.permission;

import com.lavendercode.core.tool.AgentTool;
import com.lavendercode.core.tool.Tool;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.team.TeamName;
import com.lavendercode.core.team.TeammateContext;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class ToolMetadata {

    private static final Map<String, String> REGISTRY_TO_FRIENDLY = Map.of(
        "execute_command", "Bash",
        "read_file", "Read",
        "write_file", "Write",
        "edit_file", "Edit",
        "search_file", "Glob",
        "search_content", "Grep");

    // Registration alone does not opt an arbitrary tool into the agent permission contract.
    static final Set<String> AGENT_TOOLS = Set.of(
        "Agent", "TaskList", "TaskGet", "TaskStop", "SendMessage",
        "TeamCreate", "TeamDelete", "TeamSendMessage",
        "TeamTaskCreate", "TeamTaskGet", "TeamTaskList", "TeamTaskUpdate");

    private ToolMetadata() {}

    public static ToolCallContext from(ToolCall call, Path projectRoot) {
        return from(call, projectRoot, ToolContext.empty().withCwd(projectRoot));
    }

    public static ToolCallContext from(ToolCall call, Path projectRoot, ToolContext toolContext) {
        String registryName = call.name();
        String friendlyName = REGISTRY_TO_FRIENDLY.getOrDefault(registryName, registryName);
        boolean parseFailed = call.parseError() != null || call.parameters() == null;

        ToolCategory category = categoryFor(registryName);
        String matchKey = "";
        List<Path> sandboxPaths = new ArrayList<>();
        Path workingDirectory = toolContext.resolvePath("");

        if (!parseFailed) {
            try {
                if (REGISTRY_TO_FRIENDLY.containsKey(registryName)) {
                    switch (registryName) {
                        case "execute_command" -> {
                            matchKey = stringParam(call.parameters(), "command");
                            Object workingDir = call.parameters().get("working_dir");
                            if (workingDir instanceof String dir) {
                                workingDirectory = toolContext.resolvePath(dir);
                            } else if (workingDir != null) {
                                parseFailed = true;
                            }
                        }
                        case "read_file", "write_file", "edit_file" -> {
                            String pathStr = stringParam(call.parameters(), "path");
                            matchKey = toProjectRelativePath(pathStr, projectRoot);
                            sandboxPaths.add(toolContext.resolvePath(pathStr));
                        }
                        case "search_file", "search_content" -> {
                            String dir = stringParamOrDefault(call.parameters(), "directory", ".");
                            matchKey = toProjectRelativePath(dir, projectRoot);
                            sandboxPaths.add(toolContext.resolvePath(dir));
                        }
                        default -> parseFailed = true;
                    }
                } else if (AGENT_TOOLS.contains(registryName)) {
                    if (validAgentInput(call)) {
                        matchKey = agentMatchKey(call);
                    } else {
                        parseFailed = true;
                    }
                } else if (!registryName.startsWith("mcp__")) {
                    parseFailed = true;
                }
            } catch (IllegalArgumentException e) {
                parseFailed = true;
            }
        }

        return new ToolCallContext(
            call,
            registryName,
            friendlyName,
            category,
            matchKey,
            List.copyOf(sandboxPaths),
            projectRoot,
            workingDirectory,
            parseFailed);
    }

    private static boolean validAgentInput(ToolCall call) {
        Tool tool = ToolRegistry.get(call.name());
        if (tool == null) return false;
        var schema = tool.parameters();
        var params = call.parameters();
        for (String required : schema.required()) {
            if (!(params.get(required) instanceof String value) || value.isBlank()) return false;
        }
        for (var entry : params.entrySet()) {
            var property = schema.properties().get(entry.getKey());
            if (property == null) return false;
            Object value = entry.getValue();
            boolean valid = switch (property.type()) {
                case "string" -> value instanceof String s &&
                    (property.enumValues() == null || property.enumValues().contains(s));
                case "boolean" -> value instanceof Boolean;
                case "object" -> value instanceof Map<?, ?>;
                // Team task dependencies are lists of non-empty IDs.
                case "array" -> value instanceof List<?> ids &&
                    ids.stream().allMatch(id -> id instanceof String s && !s.isBlank());
                default -> false;
            };
            if (!valid) return false;
        }
        if (params.containsKey("teamName")) TeamName.sanitize((String) params.get("teamName"));
        return true;
    }

    private static String agentMatchKey(ToolCall call) {
        var params = call.parameters();
        return switch (call.name()) {
            case "Agent" -> ToolRegistry.get(call.name()) instanceof AgentTool tool
                ? tool.resolvedRole(params).orElse("fork")
                : stringParamOrDefault(params, "subagent_type", "fork").trim();
            case "TaskList" -> "";
            case "TaskGet", "TaskStop" -> stringParam(params, "task_id");
            case "SendMessage" -> stringParam(params, "name");
            default -> {
                var member = TeammateContext.get();
                yield TeamName.sanitize(stringParamOrDefault(params, "teamName",
                    member == null ? "" : member.teamName()));
            }
        };
    }

    private static ToolCategory categoryFor(String registryName) {
        return switch (registryName) {
            case "read_file", "search_file", "search_content" -> ToolCategory.READ_ONLY;
            case "write_file", "edit_file" -> ToolCategory.FILE_WRITE;
            case "execute_command" -> ToolCategory.COMMAND;
            default -> {
                Tool tool = ToolRegistry.get(registryName);
                if (tool != null && tool.isReadOnly()) {
                    yield ToolCategory.READ_ONLY;
                }
                yield ToolCategory.COMMAND;
            }
        };
    }

    private static String stringParam(Map<String, Object> params, String key) {
        Object value = params.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    private static String stringParamOrDefault(Map<String, Object> params, String key, String defaultValue) {
        Object value = params.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        return String.valueOf(value);
    }

    private static Path resolvePath(String pathStr, Path projectRoot) {
        Path path = Paths.get(pathStr);
        if (path.isAbsolute()) {
            return path;
        }
        return projectRoot.resolve(path);
    }

    private static String toProjectRelativePath(String pathStr, Path projectRoot) {
        if (pathStr == null || pathStr.isBlank()) {
            return "";
        }
        if (".".equals(pathStr)) {
            return ".";
        }
        Path absolute = resolvePath(pathStr, projectRoot).toAbsolutePath().normalize();
        Path root = projectRoot.toAbsolutePath().normalize();
        if (absolute.startsWith(root)) {
            Path relative = root.relativize(absolute);
            if (relative.toString().isEmpty()) {
                return ".";
            }
            return relative.toString().replace('\\', '/');
        }
        return Paths.get(pathStr).normalize().toString().replace('\\', '/');
    }
}

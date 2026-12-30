package com.lavendercode.core.config;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

public record Options(
    @JsonProperty("max_tokens")
    int maxTokens,

    @JsonProperty("system_prompt")
    String systemPrompt,

    @JsonProperty("tool_system_enabled")
    Boolean toolSystemEnabled,

    @JsonProperty("command_execution_enabled")
    boolean commandExecutionEnabled,

    @JsonProperty("command_timeout_seconds")
    int commandTimeoutSeconds,

    @JsonProperty("file_operation_timeout_seconds")
    int fileOperationTimeoutSeconds,

    @JsonProperty("read_file_max_lines")
    int readFileMaxLines,

    @JsonProperty("command_output_max_chars")
    int commandOutputMaxChars,

    @JsonProperty("search_max_results")
    int searchMaxResults,

    @JsonProperty("enable_sub_agent_background")
    Boolean enableSubAgentBackground,

    @JsonProperty("coordinator_mode")
    Boolean coordinatorMode,

    @JsonProperty("fork_teammate")
    Boolean forkTeammate,

    @JsonProperty("max_concurrent_subagent_requests")
    int maxConcurrentSubagentRequests,

    @JsonProperty("task_history_limit")
    int taskHistoryLimit
) {
    public Options() {
        this(4096, "");
    }

    public Options(int maxTokens, String systemPrompt) {
        this(maxTokens, systemPrompt, true, false, 120, 30, 2000, 30000, 200, true, false, false);
    }

    public Options(int maxTokens, String systemPrompt, Boolean toolSystemEnabled,
                   boolean commandExecutionEnabled, int commandTimeoutSeconds, int fileOperationTimeoutSeconds,
                   int readFileMaxLines, int commandOutputMaxChars, int searchMaxResults,
                   Boolean enableSubAgentBackground, Boolean coordinatorMode, Boolean forkTeammate) {
        this(maxTokens, systemPrompt, toolSystemEnabled, commandExecutionEnabled, commandTimeoutSeconds,
            fileOperationTimeoutSeconds, readFileMaxLines, commandOutputMaxChars, searchMaxResults,
            enableSubAgentBackground, coordinatorMode, forkTeammate, 4, 128);
    }

    // Only the YAML/JSON boundary needs to distinguish an omitted number from an explicit 0.
    @JsonCreator
    static Options fromConfig(
            @JsonProperty("max_tokens") Integer maxTokens,
            @JsonProperty("system_prompt") String systemPrompt,
            @JsonProperty("tool_system_enabled") Boolean toolSystemEnabled,
            @JsonProperty("command_execution_enabled") boolean commandExecutionEnabled,
            @JsonProperty("command_timeout_seconds") Integer commandTimeoutSeconds,
            @JsonProperty("file_operation_timeout_seconds") Integer fileOperationTimeoutSeconds,
            @JsonProperty("read_file_max_lines") Integer readFileMaxLines,
            @JsonProperty("command_output_max_chars") Integer commandOutputMaxChars,
            @JsonProperty("search_max_results") Integer searchMaxResults,
            @JsonProperty("enable_sub_agent_background") Boolean enableSubAgentBackground,
            @JsonProperty("coordinator_mode") Boolean coordinatorMode,
            @JsonProperty("fork_teammate") Boolean forkTeammate,
            @JsonProperty("max_concurrent_subagent_requests") Integer maxConcurrentSubagentRequests,
            @JsonProperty("task_history_limit") Integer taskHistoryLimit) {
        var defaults = new Options();
        return new Options(positive("max_tokens", maxTokens, defaults.maxTokens),
            systemPrompt, toolSystemEnabled, commandExecutionEnabled,
            positive("command_timeout_seconds", commandTimeoutSeconds, defaults.commandTimeoutSeconds),
            positive("file_operation_timeout_seconds", fileOperationTimeoutSeconds, defaults.fileOperationTimeoutSeconds),
            positive("read_file_max_lines", readFileMaxLines, defaults.readFileMaxLines),
            positive("command_output_max_chars", commandOutputMaxChars, defaults.commandOutputMaxChars),
            positive("search_max_results", searchMaxResults, defaults.searchMaxResults),
            enableSubAgentBackground, coordinatorMode, forkTeammate,
            positive("max_concurrent_subagent_requests", maxConcurrentSubagentRequests, defaults.maxConcurrentSubagentRequests),
            positive("task_history_limit", taskHistoryLimit, defaults.taskHistoryLimit));
    }

    private static int positive(String key, Integer value, int fallback) {
        if (value == null) return fallback;
        if (value <= 0) throw new IllegalArgumentException("options." + key + " 必须为正整数");
        return value;
    }

    /** 兼容旧 10 参构造。 */
    public Options(
            int maxTokens,
            String systemPrompt,
            Boolean toolSystemEnabled,
            boolean commandExecutionEnabled,
            int commandTimeoutSeconds,
            int fileOperationTimeoutSeconds,
            int readFileMaxLines,
            int commandOutputMaxChars,
            int searchMaxResults,
            Boolean enableSubAgentBackground) {
        this(maxTokens, systemPrompt, toolSystemEnabled, commandExecutionEnabled,
            commandTimeoutSeconds, fileOperationTimeoutSeconds, readFileMaxLines,
            commandOutputMaxChars, searchMaxResults, enableSubAgentBackground, false, false);
    }

    public Options {
        positive("max_concurrent_subagent_requests", maxConcurrentSubagentRequests, 4);
        positive("task_history_limit", taskHistoryLimit, 128);
        if (systemPrompt == null) {
            systemPrompt = "";
        }
        if (toolSystemEnabled == null) {
            toolSystemEnabled = true;
        }
        if (enableSubAgentBackground == null) {
            enableSubAgentBackground = true;
        }
        if (coordinatorMode == null) {
            coordinatorMode = false;
        }
        if (forkTeammate == null) {
            forkTeammate = false;
        }
    }

    public Options withSystemPrompt(String newSystemPrompt) {
        return new Options(maxTokens, newSystemPrompt, toolSystemEnabled,
            commandExecutionEnabled, commandTimeoutSeconds,
            fileOperationTimeoutSeconds, readFileMaxLines,
            commandOutputMaxChars, searchMaxResults, enableSubAgentBackground,
            coordinatorMode, forkTeammate, maxConcurrentSubagentRequests, taskHistoryLimit);
    }

    public Options withCoordinatorMode(boolean enabled) {
        return new Options(maxTokens, systemPrompt, toolSystemEnabled,
            commandExecutionEnabled, commandTimeoutSeconds,
            fileOperationTimeoutSeconds, readFileMaxLines,
            commandOutputMaxChars, searchMaxResults, enableSubAgentBackground,
            enabled, forkTeammate, maxConcurrentSubagentRequests, taskHistoryLimit);
    }
}

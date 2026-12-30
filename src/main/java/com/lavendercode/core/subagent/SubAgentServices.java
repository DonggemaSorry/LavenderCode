package com.lavendercode.core.subagent;

import com.lavendercode.chat.terminal.BatchingToolExecutor;
import com.lavendercode.chat.terminal.TaskNotificationQueue;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.permission.HitlGate;
import com.lavendercode.core.permission.PermissionConfig;
import com.lavendercode.core.permission.PermissionMode;
import com.lavendercode.core.permission.PermissionPipeline;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.ProviderRegistry;
import com.lavendercode.core.provider.UsageLedger;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.worktree.WorktreeManager;
import java.nio.file.Path;
import java.util.List;
import java.util.function.Supplier;

public record SubAgentServices(
    AgentCatalog catalog,
    LlmProvider provider,
    LlmConfig config,
    Path projectRoot,
    Options options,
    PermissionPipeline parentPipeline,
    HitlGate hitlGate,
    TaskManager taskManager,
    TaskNotificationQueue notificationQueue,
    ForegroundSubAgentTracker foregroundTracker,
    Supplier<List<Message>> parentMessagesSupplier,
    WorktreeManager worktreeManager
) {
    public SubAgentServices(
        AgentCatalog catalog,
        LlmProvider provider,
        LlmConfig config,
        Path projectRoot,
        Options options,
        PermissionPipeline parentPipeline,
        HitlGate hitlGate,
        TaskManager taskManager,
        TaskNotificationQueue notificationQueue,
        ForegroundSubAgentTracker foregroundTracker,
        Supplier<List<Message>> parentMessagesSupplier) {
        this(catalog, provider, config, projectRoot, options, parentPipeline, hitlGate,
            taskManager, notificationQueue, foregroundTracker, parentMessagesSupplier, null);
    }

    public SubAgentServices(
        AgentCatalog catalog,
        LlmProvider provider,
        LlmConfig config,
        SubAgentLoopRunner.ToolBatchExecutor toolExecutor,
        Path projectRoot) {
        this(catalog, provider, config, projectRoot, new Options(),
            null, (req, flag) -> com.lavendercode.core.permission.HitlChoice.ALLOW_ONCE,
            null, null, null, () -> List.of(), null);
    }

    public SubAgentLoopRunner.ToolBatchExecutor createToolExecutor(AgentDefinition def) {
        return createToolExecutor(def, ToolContext.empty());
    }

    public SubAgentLoopRunner.ToolBatchExecutor createToolExecutor(AgentDefinition def, ToolContext ctx) {
        PermissionMode mode = def.permissionMode() != null ? def.permissionMode() : PermissionMode.DEFAULT;
        var pipeline = parentPipeline != null ? parentPipeline
            : PermissionPipeline.create(PermissionConfig.empty(), () -> mode, hitlGate);
        var subPipeline = pipeline.forSubAgent(mode, new SubAgentHitlGate(hitlGate, def.name()));
        Options opts = options != null ? options : new Options();
        var batch = new BatchingToolExecutor(
            opts.fileOperationTimeoutSeconds(),
            opts.commandTimeoutSeconds(),
            subPipeline,
            projectRoot,
            null,
            ctx != null ? ctx : ToolContext.empty());
        return (calls, flag) -> batch.execute(calls, e -> {}, flag);
    }

    public SubAgentLoopRunner createRunner(AgentDefinition def) {
        return createRunner(def, ToolContext.empty());
    }

    public SubAgentLoopRunner createRunner(AgentDefinition def, ToolContext ctx) {
        LlmConfig request = requestConfig(def);
        LlmProvider transport = provider;
        if (request != null && !request.providers().isEmpty()
                && !request.providers().getFirst().protocol().equals(config.providers().getFirst().protocol())) {
            transport = ProviderRegistry.get(request.providers().getFirst().protocol());
        }
        var model = request == null || request.providers().isEmpty() ? "unknown" : request.providers().getFirst().model();
        var ledger = taskManager == null ? null : taskManager.usage();
        return new SubAgentLoopRunner(transport, request, createToolExecutor(def, ctx), def.maxTurns(),
            def.permissionMode() == PermissionMode.PLAN,
            ledger == null ? UsageLedger.Meter.NONE : ledger.child(def.name(), model),
            taskManager == null ? null : taskManager.requests());
    }

    // A role can select a configured alias, never a URL or credential from its Markdown.
    LlmConfig requestConfig(AgentDefinition def) {
        if (config == null || config.providers().isEmpty()) return config;
        var selected = config.providers().getFirst();
        String alias = def.model();
        if (alias != null && !alias.isBlank() && !"inherit".equals(alias)) {
            String name = config.subagentModels().get(alias);
            if (name == null) {
                System.getLogger(SubAgentServices.class.getName()).log(System.Logger.Level.WARNING,
                    "子 Agent {0} 未配置模型别名 {1}，沿用主模型 {2}", def.name(), alias, selected.model());
            } else {
                selected = config.providers().stream().filter(p -> name.equals(p.name())).findFirst().orElseThrow();
            }
        }
        String prompt = config.options().systemPrompt();
        if (def.systemPrompt() != null && !def.systemPrompt().isBlank()) {
            prompt = prompt.isBlank() ? def.systemPrompt() : prompt + "\n\n" + def.systemPrompt();
        }
        return new LlmConfig(List.of(selected), config.options().withSystemPrompt(prompt));
    }

    public boolean hasForegroundSubAgent() {
        return foregroundTracker != null && foregroundTracker.isActive();
    }

    public List<Message> parentMessages() {
        return parentMessagesSupplier != null ? parentMessagesSupplier.get() : List.of();
    }
}

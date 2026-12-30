package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.PersistingSessionManager;
import com.lavendercode.chat.session.RestoreResult;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.chat.session.SessionRestorer;
import com.lavendercode.chat.session.SessionTranscriptWriter;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.context.CompactTrigger;
import com.lavendercode.core.context.ContextEvent;
import com.lavendercode.core.context.ContextWindowDefaults;
import com.lavendercode.core.context.ContextManager;
import com.lavendercode.core.context.SessionHandle;
import com.lavendercode.core.context.TokenEstimator;
import com.lavendercode.core.hook.HookConfig;
import com.lavendercode.core.hook.HookConfigLoader;
import com.lavendercode.core.hook.HookEngine;
import com.lavendercode.core.hook.HookEngineImpl;
import com.lavendercode.core.hook.HookEvent;
import com.lavendercode.core.hook.HookPayload;
import com.lavendercode.core.memory.MemoryService;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.subagent.*;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.tool.*;
import com.lavendercode.core.prompt.SystemPromptAssembler;
import com.lavendercode.core.prompt.EnvironmentInfoCollector;
import com.lavendercode.core.prompt.ToolDescriptionEnhancer;
import com.lavendercode.core.worktree.WorktreeManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

public class NetworkOrchestrator {

    private static final String APP_VERSION = "1.0.0";
    private static final int MAX_AGENT_ITERATIONS = 120;

    final DeltaBuffer deltaBuffer;
    final BlockingQueue<RenderEvent> renderQueue;
    final BlockingQueue<InputEvent> inputQueue;
    final SessionManager sessionManager;
    private final LlmProvider provider;
    final String modelName;
    private final LlmConfig config;
    final Options options;
    private final ScheduledExecutorService timerScheduler;
    final Path projectRoot;
    final SessionHandle handle;

    private final BatchingToolExecutor batchExecutor;
    final TokenAccumulator tokenAccumulator = new TokenAccumulator();
    final PermissionModeManager modeManager;
    private final HitlCoordinator hitlCoordinator;
    private final PermissionPipeline permissionPipeline;
    final ContextManager contextManager;
    private final String fileInstructions;
    private final Supplier<String> memoryIndexSupplier;
    final MemoryService memoryService;
    private final ReentrantLock sessionLock = new ReentrantLock();
    private HookEngineImpl hookEngine;

    private final AgentCatalog agentCatalog;
    private final TaskManager taskManager;
    private final TaskNotificationQueue taskNotificationQueue;
    private final Map<String, LeadMailQueue> leadMail = new java.util.HashMap<>();
    private LeadMailWatcher leadMailWatcher;
    private final ForegroundSubAgentTracker foregroundTracker;
    private final SubAgentServices subAgentServices;
    final WorktreeManager worktreeManager;
    final com.lavendercode.core.team.TeamManager teamManager;
    volatile Path activeCwd;

    public HookEngine hookEngine() { return hookEngine; }

    public SubAgentServices subAgentServices() {
        return subAgentServices;
    }

    public TaskNotificationQueue taskNotificationQueue() {
        return taskNotificationQueue;
    }

    volatile ReActLoop currentLoop;
    private TaskProgress taskProgress;
    private volatile Thread loopThread;
    private volatile ScheduledFuture<?> timerTask;
    private volatile ResponseTimer currentTimer;
    private boolean awaitingFirstText;
    private volatile boolean resuming;
    volatile int turnCount;
    private volatile String lastUserMessage = "";

    private com.lavendercode.core.command.CommandRegistry commandRegistry;
    private com.lavendercode.core.command.CommandContext commandContext;

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot) {
        this(deltaBuffer, renderQueue, inputQueue, sessionManager, provider,
            providerName, modelName, config, timerScheduler, projectRoot,
            com.lavendercode.core.context.NoOpContextManager.INSTANCE);
    }

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot,
                               ContextManager contextManager) {
        this(deltaBuffer, renderQueue, inputQueue, sessionManager, provider,
            providerName, modelName, config, timerScheduler, projectRoot, contextManager,
            "", new MemoryService(projectRoot, Path.of(System.getProperty("user.home"))));
    }

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot,
                               ContextManager contextManager,
                               String fileInstructions,
                               Supplier<String> memoryIndexSupplier) {
        this(deltaBuffer, renderQueue, inputQueue, sessionManager, provider,
            providerName, modelName, config, timerScheduler, projectRoot, contextManager,
            fileInstructions, memoryIndexSupplier, null);
    }

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot,
                               ContextManager contextManager,
                               String fileInstructions,
                               MemoryService memoryService) {
        this(deltaBuffer, renderQueue, inputQueue, sessionManager, provider,
            providerName, modelName, config, timerScheduler, projectRoot, contextManager,
            fileInstructions, memoryService, null);
    }

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot,
                               ContextManager contextManager,
                               String fileInstructions,
                               Supplier<String> memoryIndexSupplier,
                               SessionHandle handle) {
        this.deltaBuffer = deltaBuffer;
        this.renderQueue = renderQueue;
        this.inputQueue = inputQueue;
        this.sessionManager = sessionManager;
        this.provider = provider;
        this.modelName = modelName;
        this.config = config;
        this.options = config.options();
        this.timerScheduler = timerScheduler;
        this.projectRoot = projectRoot;
        this.handle = handle;

        PermissionConfig permConfig = PermissionConfigLoader.load(
            projectRoot,
            Path.of(System.getProperty("user.home")).resolve(".lavendercode"));
        this.modeManager = new PermissionModeManager(permConfig.defaultMode());
        this.hitlCoordinator = new HitlCoordinator(renderQueue);
        this.permissionPipeline = PermissionPipeline.create(
            permConfig, modeManager::getMode, hitlCoordinator);
        this.batchExecutor = new BatchingToolExecutor(
            options.fileOperationTimeoutSeconds(),
            options.commandTimeoutSeconds(),
            permissionPipeline,
            projectRoot);
        this.contextManager = contextManager != null ? contextManager : com.lavendercode.core.context.NoOpContextManager.INSTANCE;
        this.contextManager.setEventSink(this::onContextEvent);
        this.fileInstructions = fileInstructions != null ? fileInstructions : "";
        this.memoryIndexSupplier = memoryIndexSupplier != null ? memoryIndexSupplier : () -> "";
        this.memoryService = null;
        initHookEngine();
        this.agentCatalog = initAgentCatalog();
        this.taskManager = new TaskManager(tokenAccumulator.ledger(), options);
        this.taskNotificationQueue = initTaskNotifications();
        this.foregroundTracker = new ForegroundSubAgentTracker();
        this.worktreeManager = initWorktreeManager(projectRoot);
        this.activeCwd = worktreeManager != null && worktreeManager.currentSession() != null
            ? worktreeManager.currentSession().worktreePath() : null;
        this.teamManager = new com.lavendercode.core.team.TeamManager(
            Path.of(System.getProperty("user.home")),
            worktreeManager,
            taskManager,
            new com.lavendercode.core.task.AgentNameRegistry());
        this.subAgentServices = new SubAgentServices(
            agentCatalog, provider, config, projectRoot, options,
            permissionPipeline, hitlCoordinator, taskManager,
            taskNotificationQueue, foregroundTracker,
            () -> sessionManager.getHistory(),
            worktreeManager);
    }

    public NetworkOrchestrator(DeltaBuffer deltaBuffer,
                               BlockingQueue<RenderEvent> renderQueue,
                               BlockingQueue<InputEvent> inputQueue,
                               SessionManager sessionManager, LlmProvider provider,
                               String providerName, String modelName, LlmConfig config,
                               ScheduledExecutorService timerScheduler,
                               Path projectRoot,
                               ContextManager contextManager,
                               String fileInstructions,
                               MemoryService memoryService,
                               SessionHandle handle) {
        this.deltaBuffer = deltaBuffer;
        this.renderQueue = renderQueue;
        this.inputQueue = inputQueue;
        this.sessionManager = sessionManager;
        this.provider = provider;
        this.modelName = modelName;
        this.config = config;
        this.options = config.options();
        this.timerScheduler = timerScheduler;
        this.projectRoot = projectRoot;
        this.handle = handle;

        PermissionConfig permConfig = PermissionConfigLoader.load(
            projectRoot,
            Path.of(System.getProperty("user.home")).resolve(".lavendercode"));
        this.modeManager = new PermissionModeManager(permConfig.defaultMode());
        this.hitlCoordinator = new HitlCoordinator(renderQueue);
        this.permissionPipeline = PermissionPipeline.create(
            permConfig, modeManager::getMode, hitlCoordinator);
        this.batchExecutor = new BatchingToolExecutor(
            options.fileOperationTimeoutSeconds(),
            options.commandTimeoutSeconds(),
            permissionPipeline,
            projectRoot);
        this.contextManager = contextManager != null ? contextManager : com.lavendercode.core.context.NoOpContextManager.INSTANCE;
        this.contextManager.setEventSink(this::onContextEvent);
        this.fileInstructions = fileInstructions != null ? fileInstructions : "";
        this.memoryService = memoryService != null
            ? memoryService
            : new MemoryService(projectRoot, Path.of(System.getProperty("user.home")));
        this.memoryService.setUsageLedger(tokenAccumulator.ledger());
        this.memoryIndexSupplier = this.memoryService::currentIndex;
        initHookEngine();
        this.agentCatalog = initAgentCatalog();
        this.taskManager = new TaskManager(tokenAccumulator.ledger(), options);
        this.taskNotificationQueue = initTaskNotifications();
        this.foregroundTracker = new ForegroundSubAgentTracker();
        this.worktreeManager = initWorktreeManager(projectRoot);
        this.activeCwd = worktreeManager != null && worktreeManager.currentSession() != null
            ? worktreeManager.currentSession().worktreePath() : null;
        this.teamManager = new com.lavendercode.core.team.TeamManager(
            Path.of(System.getProperty("user.home")),
            worktreeManager,
            taskManager,
            new com.lavendercode.core.task.AgentNameRegistry());
        this.subAgentServices = new SubAgentServices(
            agentCatalog, provider, config, projectRoot, options,
            permissionPipeline, hitlCoordinator, taskManager,
            taskNotificationQueue, foregroundTracker,
            () -> sessionManager.getHistory(),
            worktreeManager);
    }

    private static WorktreeManager initWorktreeManager(Path projectRoot) {
        try {
            WorktreeManager mgr = new WorktreeManager(projectRoot);
            Thread.startVirtualThread(() -> {
                try {
                    mgr.sweepStale(Instant.now().minus(24, ChronoUnit.HOURS));
                } catch (Exception e) {
                    System.err.println("WARN: Worktree sweepStale 失败: " + e.getMessage());
                }
            });
            warnIfGitignoreMissingWorktreeEntries(projectRoot);
            return mgr;
        } catch (Exception e) {
            System.err.println("WARN: Worktree 功能未启用: " + e.getMessage());
            return null;
        }
    }

    private static void warnIfGitignoreMissingWorktreeEntries(Path projectRoot) {
        Path gi = projectRoot.resolve(".gitignore");
        if (!Files.isRegularFile(gi)) {
            return;
        }
        try {
            String text = Files.readString(gi);
            if (!text.contains(".lavendercode/worktrees/")
                || !text.contains(".lavendercode/worktree_session.json")) {
                System.err.println("WARN: 建议在 .gitignore 中忽略 .lavendercode/worktrees/ 与 "
                    + ".lavendercode/worktree_session.json（未自动修改）");
            }
        } catch (IOException ignored) {
        }
    }

    private AgentCatalog initAgentCatalog() {
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        Path userAgents = Path.of(System.getProperty("user.home")).resolve(".lavendercode/agents");
        catalog.loadFromDirectory(userAgents, AgentCatalog.Source.USER);
        catalog.loadFromDirectory(projectRoot.resolve(".lavendercode/agents"), AgentCatalog.Source.PROJECT);
        return catalog;
    }

    public void registerSubAgentTools() {
        if (options.toolSystemEnabled()) {
            ToolRegistry.register(new AgentTool(subAgentServices, teamManager));
            ToolRegistry.register(new TaskListTool(taskManager));
            ToolRegistry.register(new TaskGetTool(taskManager));
            ToolRegistry.register(new TaskStopTool(taskManager));
            ToolRegistry.register(new SendMessageTool(taskManager, subAgentServices));
            ToolRegistry.register(new TeamCreateTool(teamManager));
            ToolRegistry.register(new TeamDeleteTool(teamManager));
            ToolRegistry.register(new TeamTaskCreateTool(teamManager));
            ToolRegistry.register(new TeamTaskGetTool(teamManager));
            ToolRegistry.register(new TeamTaskListTool(teamManager));
            ToolRegistry.register(new TeamTaskUpdateTool(teamManager));
            ToolRegistry.register(new TeamSendMessageTool(teamManager,
                new DefaultTeammateResumeHandler(teamManager, subAgentServices)));
            if (com.lavendercode.core.coordinator.Coordinator.isEnabled(options)) {
                modeManager.setCoordinatorMode(true);
            }
            startLeadMailWatcher();
        }
    }

    private void startLeadMailWatcher() {
        if (leadMailWatcher != null) {
            return;
        }
        leadMailWatcher = new LeadMailWatcher(teamManager, inputQueue::offer);
        leadMailWatcher.start();
    }

    void handleTeamUpdate(InputEvent.TeamUpdate update) {
        // This event may already have been queued when the user switched sessions.
        if (update.sessionId() == null) return;
        leadMail.computeIfAbsent(update.sessionId(), key -> new LeadMailQueue()).offer(update.reminder());
        if (update.sessionId().equals(taskManager.sessionId()) && currentLoop == null && !resuming) {
            startTask("[team-update] 有队员汇报，请根据 inbox 继续协调或回复。", null);
        }
    }

    private TaskNotificationQueue initTaskNotifications() {
        String id = handle != null ? handle.sessionId()
            : sessionManager instanceof PersistingSessionManager p ? p.currentSessionId() : null;
        bindTaskSession(id);
        var queue = new TaskNotificationQueue(taskManager::sessionId, options.taskHistoryLimit());
        taskManager.subscribeDone(queue::offer);
        return queue;
    }

    String requestStatus() {
        return taskManager.requests().report() + " · 未投递已过期 " + taskNotificationQueue.expiredCount();
    }

    void bindTaskSession(String id) {
        taskManager.switchSession(id == null ? java.util.UUID.randomUUID().toString() : id);
    }

    private void initHookEngine() {
        HookConfig hookConfig = new HookConfigLoader().load(projectRoot);
        this.hookEngine = new HookEngineImpl(hookConfig);
    }

    private void dispatchHook(HookEvent event, HookPayload payload) {
        if (hookEngine != null) {
            hookEngine.dispatch(event, payload, new AtomicBoolean(false));
        }
    }

    private HookPayload sessionPayload(HookEvent event) {
        return HookPayload.builder(event)
            .sessionId(handle != null ? handle.sessionId() : "")
            .cwd(projectRoot)
            .mode(modeManager.getMode().label())
            .build();
    }

    private void onContextEvent(ContextEvent event) {
        switch (event) {
            case ContextEvent.Compacting c -> {
                dispatchHook(HookEvent.PreCompact, sessionPayload(HookEvent.PreCompact));
                safePut(new RenderEvent.AddSystemMessage("[" + c.message() + "]"));
            }
            case ContextEvent.Compacted c -> {
                tokenAccumulator.ledger().summary(c.summaryUsage());
                safePut(new RenderEvent.AddSystemMessage(
                    "[已压缩，估算 " + c.tokensBefore() + " → " + c.tokensAfter() + " tokens"
                        + c.summaryUsage().description() + "]"));
                var payload = HookPayload.builder(HookEvent.PostCompact)
                    .sessionId(handle != null ? handle.sessionId() : "")
                    .cwd(projectRoot)
                    .mode(modeManager.getMode().label())
                    .put("tokens_before", c.tokensBefore())
                    .put("tokens_after", c.tokensAfter())
                    .put("summary_usage", c.summaryUsage())
                    .build();
                dispatchHook(HookEvent.PostCompact, payload);
            }
            case ContextEvent.CompactFailed f -> {
                tokenAccumulator.ledger().summary(f.summaryUsage());
                safePut(new RenderEvent.AddSystemMessage("[压缩失败: " + f.reason() + f.summaryUsage().description() + "]"));
            }
        }
    }

    public HitlCoordinator hitlCoordinator() {
        return hitlCoordinator;
    }

    public boolean isAgentRunning() {
        return currentLoop != null;
    }

    public boolean isResuming() {
        return resuming;
    }

    public void run() {
        safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName, "", 0));
        dispatchHook(HookEvent.SessionStart, sessionPayload(HookEvent.SessionStart));
        try {
            while (true) {
                InputEvent event = inputQueue.poll(100, TimeUnit.MILLISECONDS);
                if (event == null) {
                    continue;
                }

                switch (event) {
                    case InputEvent.SendMessage msg -> handleSendMessage(msg);
                    case InputEvent.TeamUpdate update -> handleTeamUpdate(update);
                    case InputEvent.ResumeSession resume -> handleResumeSession(resume.sessionId());
                    case InputEvent.ExecuteCommand cmd -> {
                        try {
                            if (handleCommand(cmd.rawInput())) {
                                return;
                            }
                        } finally {
                            if (cmd.terminalReleased() != null) {
                                cmd.terminalReleased().countDown();
                            }
                        }
                    }
                    case InputEvent.CyclePermissionMode __ -> {
                        modeManager.cycleMode();
                        int tokens = tokenAccumulator.getTotal();
                        safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName, null, tokens));
                    }
                    case InputEvent.HitlChoice hc -> hitlCoordinator.complete(hc.prompt(), hc.choice());
                    case InputEvent.CancelAgent __ -> handleCancelOrAdopt();
                    case InputEvent.ScrollEvent __ -> {
                        // Scroll events removed in native-scroll mode
                    }
                    case InputEvent.Shutdown __ -> {
                        handleShutdown();
                        return;
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            permissionPipeline.revokeSessionApprovals();
        }
    }

    public void bindCommandSystem(com.lavendercode.core.command.CommandRegistry registry,
                                   com.lavendercode.core.command.CommandContext context) {
        this.commandRegistry = registry;
        this.commandContext = context;
    }

    void handleCancelOrAdopt() {
        if (subAgentServices.hasForegroundSubAgent()) {
            String taskId = foregroundTracker.adoptToBackground(taskManager, "esc-adopted");
            if (taskId != null) {
                safePut(new RenderEvent.AddSystemMessage("[子 Agent 已切换后台: " + taskId + "]"));
                return;
            }
        }
        if (currentLoop != null) {
            currentLoop.cancel();
        }
    }

    void handleSendMessage(InputEvent.SendMessage msg) {
        startTask(msg.text(), null);
    }

    void continueTask(String args) {
        if (currentLoop != null || resuming) {
            return;
        }
        boolean checked = args != null && "--checked".equals(args.strip());
        if (args != null && !args.isBlank() && !checked) {
            safePut(new RenderEvent.AddSystemMessage("用法 · /continue [--checked]"));
            return;
        }
        TaskProgress progress = taskProgress;
        if (progress == null || progress.finished()) {
            safePut(new RenderEvent.AddSystemMessage("[没有可继续的任务]"));
            return;
        }
        if (!progress.directory().equals(taskDirectory()) || !Files.isDirectory(progress.directory())) {
            safePut(new RenderEvent.AddSystemMessage("[请先切换到原任务工作目录] " + progress.directory()));
            return;
        }
        if (!checked && !progress.unconfirmedOperations().isEmpty()) {
            safePut(new RenderEvent.AddSystemMessage(progress.resumeNotice()));
            return;
        }
        startTask(progress.continuationPrompt(), progress);
    }

    void showTaskChanges(String command, String args) {
        String message;
        if (!command.equals("export-patch") && args != null && !args.isBlank()) {
            message = "用法 · /" + command;
        } else if (taskProgress == null || taskProgress.changes() == null) {
            message = "[没有任务变更记录]";
        } else {
            try {
                message = taskChangesMessage(taskProgress, command, args);
            } catch (IOException | java.io.UncheckedIOException | java.nio.file.InvalidPathException e) {
                message = "[任务变更操作失败] " + e.getMessage();
            }
        }
        safePut(new RenderEvent.AddSystemMessage(message));
    }

    private String taskChangesMessage(TaskProgress progress, String command, String args) throws IOException {
        TaskChanges changes = progress.changes();
        String problem = progress.changeProblem();
        if (!progress.unconfirmedOperations().isEmpty()) {
            problem = "任务包含结果待核查的操作";
        }
        if (command.equals("undo")) {
            if (modeManager.getMode() == com.lavendercode.core.permission.PermissionMode.PLAN) {
                return "[计划模式下无法撤销文件变更]";
            }
            if (!progress.directory().equals(taskDirectory())) {
                return "[请先切换到原任务工作目录] " + progress.directory();
            }
            if (problem != null) return "[无法撤销任务变更] " + problem;
            int count = changes.undo();
            if (count == 0) return "[没有可撤销的任务文件变更]";
            progress.markUndone();
            return "[已撤销任务文件变更] " + count + " 个文件";
        }
        String notice = problem == null ? "" : "[任务变更记录不完整] " + problem + "\n";
        if (command.equals("export-patch")) {
            Path file = changes.exportPatch(args);
            return notice + (file == null ? "[没有可导出的任务文件变更]" : "[已导出任务补丁] " + file);
        }
        String patch = new String(changes.patch(), java.nio.charset.StandardCharsets.UTF_8);
        if (patch.isEmpty()) return notice + "[没有记录到任务文件变更]";
        String visible = patch.replace("\r\n", "\n").replaceAll("[\\p{Cntrl}&&[^\\n\\t]]", "�");
        List<String> lines = visible.lines().limit(201).toList();
        String preview = String.join("\n", lines.subList(0, Math.min(lines.size(), 200)));
        if (lines.size() > 200 || preview.length() > 16_000) {
            preview = preview.substring(0, Math.min(preview.length(), 16_000)) + "\n[用 /export-patch 查看完整补丁]";
        }
        return notice + preview;
    }

    private Path taskDirectory() {
        return (activeCwd != null ? activeCwd : projectRoot).toAbsolutePath().normalize();
    }

    private void startTask(String message, TaskProgress previous) {
        if (currentLoop != null || resuming) {
            return;
        }

        // UserPromptSubmit hook intercept
        if (hookEngine != null) {
            var payload = HookPayload.builder(HookEvent.UserPromptSubmit)
                .sessionId(handle != null ? handle.sessionId() : "")
                .cwd(projectRoot)
                .mode(modeManager.getMode().label())
                .put("prompt", message)
                .build();
            var intercept = hookEngine.dispatch(HookEvent.UserPromptSubmit, payload, new AtomicBoolean(false));
            if (intercept.blocked()) {
                deltaBuffer.forceFlush();
                safePut(new RenderEvent.AddSystemMessage(
                    "[hook " + intercept.hookName() + "] " + intercept.reason()));
                safePut(new RenderEvent.FinalizeMessage());
                return;
            }
        }

        if (previous == null) tokenAccumulator.startTask();
        deltaBuffer.forceFlush();
        safePut(new RenderEvent.AddUserMessage(previous == null ? message : "/continue"));
        lastUserMessage = previous == null ? message : previous.request();

        String systemPrompt = options.systemPrompt();
        if (modeManager.isCoordinatorMode()) {
            systemPrompt = systemPrompt + com.lavendercode.core.coordinator.Coordinator.SYSTEM_PROMPT_SUFFIX;
        }
        String stablePrompt = SystemPromptAssembler.assemble(
            systemPrompt, fileInstructions, currentMemoryIndex());
        String envInfo = EnvironmentInfoCollector.collect(modelName, APP_VERSION);
        List<ToolDefinition> toolDefs = ToolDescriptionEnhancer.enhance(
            modeManager.getToolDefinitions(options.toolSystemEnabled()));

        Path directory = taskDirectory();
        var toolExec = batchExecutor.withToolContext(ToolContext.empty().withCwd(directory));
        var loop = new ReActLoop(provider, sessionManager, toolExec, tokenAccumulator,
            MAX_AGENT_ITERATIONS, 3, contextManager);
        loop.setConfig(config, toolDefs, stablePrompt, envInfo, modeManager);
        if (hookEngine != null) loop.setHookEngine(hookEngine);
        loop.setTaskNotificationQueue(taskNotificationQueue);
        loop.setLeadMailQueue(leadMail.computeIfAbsent(taskManager.sessionId(), key -> new LeadMailQueue()));
        Path sessionDirectory = handle == null ? null : handle.paths().sessionRoot();
        var progress = previous == null ? new TaskProgress(sessionDirectory, message, directory) : previous;
        taskProgress = progress;
        loop.setTaskProgress(progress);
        currentLoop = loop;

        startTimer();

        final ReActLoop loopRef = loop;
        loopThread = new Thread(() -> {
            sessionLock.lock();
            try {
                progress.begin(previous != null);
                loopRef.run(message, event -> {
                    if (event instanceof AgentEvent.Stopped stop
                            && (stop.reason() == AgentEvent.StopReason.VERIFICATION_REQUIRED
                            || stop.reason() == AgentEvent.StopReason.VERIFICATION_FAILED)) {
                        onAgentEvent(new AgentEvent.Stopped(stop.reason(), stop.message() + "\n" + progress.report()));
                        return;
                    }
                    onAgentEvent(event);
                    if (event instanceof AgentEvent.Complete || event instanceof AgentEvent.Stopped
                            || event instanceof AgentEvent.Error) {
                        showTaskEvidence(progress);
                    }
                });
            } catch (Exception e) {
                deltaBuffer.forceFlush();
                stopTimer();
                safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName, "请求失败",
                    tokenAccumulator.getTotal()));
                safePut(new RenderEvent.FinalizeMessage());
                safePut(new RenderEvent.AddSystemMessage("[Error] " + e.getMessage()));
                showTaskEvidence(progress);
            } finally {
                stopTimer();
                currentLoop = null;
                loopThread = null;
                sessionLock.unlock();
            }
        }, "lavender-react-loop");
        loopThread.start();
    }

    private void showTaskEvidence(TaskProgress progress) {
        String report = progress.report();
        if (!report.isEmpty()) {
            safePut(new RenderEvent.AddSystemMessage(report));
        }
    }

    private void onAgentEvent(AgentEvent event) {
        switch (event) {
            case AgentEvent.RoundStart rs -> {
                awaitingFirstText = true;
                safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName,
                    "第 " + rs.round() + " 轮 · 等待模型", tokenAccumulator.getTotal()));
            }
            case AgentEvent.Content c -> {
                deltaBuffer.append(new DeltaBuffer.BufferedEvent(
                    DeltaBuffer.BufferedEvent.Type.CONTENT_DELTA, c.text(), 0));
                if (awaitingFirstText && !c.text().isBlank()) {
                    awaitingFirstText = false;
                    deltaBuffer.forceFlush();
                }
            }
            case AgentEvent.ToolCallStart tcs -> {
                deltaBuffer.forceFlush();
                safePut(new RenderEvent.ToolCallRender(
                    tcs.toolCallId(), tcs.toolName(), Map.of(), "准备中…"));
            }
            case AgentEvent.ToolCallEnd tce -> {
                deltaBuffer.forceFlush();
                var tc = tce.toolCall();
                safePut(new RenderEvent.ToolCallRender(
                    tc.id(), tc.name(), tc.parameters(), "待校验…"));
            }
            case AgentEvent.ToolResultReady trr ->
                safePut(new RenderEvent.ToolResultRender(
                    trr.toolCallId(), trr.result().summary(),
                    trr.result().success(),
                    trr.result().content() != null ? trr.result().content().length() : 0));
            case AgentEvent.Usage u ->
                safePut(new RenderEvent.StatusUpdate(
                    modeManager.displayLabel(), modelName, null,
                    (int) Math.min(Integer.MAX_VALUE, (long) u.inputTokens() + u.outputTokens())));
            case AgentEvent.RoundEnd re -> { /* no-op */ }
            case AgentEvent.Complete c -> {
                deltaBuffer.forceFlush();
                long seconds = stopTimer();
                turnCount++;
                int finalTokens = tokenAccumulator.getTotal();
                safePut(new RenderEvent.StatusUpdate(
                    modeManager.displayLabel(), modelName, (c.verified() ? "验收通过" : "回答结束") + " (" + seconds + "s)", finalTokens));
                safePut(new RenderEvent.FinalizeMessage());
                if (memoryService != null) {
                    memoryService.maybeUpdateAsync(provider, config, sessionManager.getHistory(), turnCount,
                        lastUserMessage, this::showMemoryUpdateFailure);
                }
            }
            case AgentEvent.Stopped s -> {
                deltaBuffer.forceFlush();
                stopTimer();
                String status = switch (s.reason()) {
                    case VERIFICATION_REQUIRED -> "待验证";
                    case VERIFICATION_FAILED -> "验证未通过";
                    case MODEL_TRUNCATED -> "输出截断";
                    case MODEL_FILTERED -> "模型拒绝或过滤";
                    case MODEL_INCOMPLETE -> "输出未完成";
                    case NO_PROGRESS -> "查询无进展";
                    default -> "已停止";
                };
                safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName, status,
                    tokenAccumulator.getTotal()));
                safePut(new RenderEvent.FinalizeMessage());
                String hint = s.reason() == AgentEvent.StopReason.MODEL_TRUNCATED ? "。输入 /continue 继续" : "";
                safePut(new RenderEvent.AddSystemMessage("[" + s.message() + hint + "]"));
            }
            case AgentEvent.Error e -> {
                deltaBuffer.forceFlush();
                stopTimer();
                safePut(new RenderEvent.StatusUpdate(modeManager.displayLabel(), modelName, "请求失败",
                    tokenAccumulator.getTotal()));
                safePut(new RenderEvent.FinalizeMessage());
                safePut(new RenderEvent.AddSystemMessage("[Error] " + e.message()));
            }
        }
    }

    private void showMemoryUpdateFailure(MemoryService.UpdateFailure failure) {
        String notice = failure.invalidResponse() ? "记忆未更新，模型返回的格式无效。" : "记忆更新失败。";
        Path logPath = failure.logPath();
        if (logPath == null) {
            notice += "日志文件无法写入。";
        } else {
            Path root = projectRoot.toAbsolutePath().normalize();
            Path file = logPath.toAbsolutePath().normalize();
            Path location = file.startsWith(root) ? root.relativize(file) : file;
            notice += "详情见 " + location.toString().replace('\\', '/');
        }
        safePut(new RenderEvent.AddSystemMessage(notice));
    }

    private String currentMemoryIndex() {
        return memoryService != null ? memoryService.currentIndex() : memoryIndexSupplier.get();
    }

    void handleResumeSession(String sessionId) {
        String blocked = ResumeGate.check(isAgentRunning(), resuming);
        if (blocked != null) {
            safePut(new RenderEvent.AddSystemMessage("[" + blocked + "]"));
            safePut(new RenderEvent.FinalizeMessage());
            return;
        }

        resuming = true;
        sessionLock.lock();
        try {
            Path sessions = projectRoot.resolve(".lavendercode/sessions").toAbsolutePath().normalize();
            Path directory = sessions.resolve(sessionId).normalize();
            if (!sessions.equals(directory.getParent())) {
                throw new IOException("无效的会话目录");
            }
            Path jsonl = directory.resolve("conversation.jsonl");
            if (!Files.isRegularFile(jsonl)) throw new IOException("未找到会话记录");
            // The context manager still points to the old conversation until replaceHistory below.
            RestoreResult result = SessionRestorer.restore(jsonl, null, contextWindow(), null);

            String reminder = result.timeSpanReminderOrNull();
            List<Message> messagesForHistory = withoutTrailingReminder(result.messages(), reminder);

            if (sessionManager instanceof PersistingSessionManager persisting && handle != null) {
                var nextWriter = SessionTranscriptWriter.open(jsonl);
                try {
                    handle.rebind(sessionId);
                    persisting.swapWriter(nextWriter);
                } catch (IOException e) {
                    try {
                        nextWriter.close();
                    } catch (IOException closeError) {
                        e.addSuppressed(closeError);
                    }
                    throw e;
                }
                persisting.suspendPersistence();
                try {
                    persisting.replaceHistory(messagesForHistory);
                    resetSessionApprovals();
                } finally {
                    persisting.resumePersistence();
                }
                if (reminder != null) {
                    persisting.addUserMessage(reminder);
                }
            } else {
                sessionManager.replaceHistory(result.messages());
                resetSessionApprovals();
            }
            bindTaskSession(sessionId);

            if (hookEngine != null) {
                dispatchHook(HookEvent.SessionEnd, sessionPayload(HookEvent.SessionEnd));
                hookEngine.clearOnce();
            }
            tokenAccumulator.reset();
            boolean compacted = SessionRestorer.maybeCompact(sessionManager, contextManager, contextWindow(),
                new TokenEstimator(), tokenAccumulator.ledger()::summary);
            int count = sessionManager.getMessageCount();
            safePut(new RenderEvent.AddSystemMessage(
                "[已恢复会话 " + sessionId + "，共 " + count + " 条消息" + (compacted ? "，已压缩上下文" : "") + "]"));
            taskProgress = null;
            try {
                taskProgress = TaskProgress.load(directory);
                if (taskProgress != null && !taskProgress.finished()) {
                    safePut(new RenderEvent.AddSystemMessage(taskProgress.resumeNotice()));
                }
            } catch (IOException e) {
                safePut(new RenderEvent.AddSystemMessage("[无法读取任务检查点] " + e.getMessage()));
            }
            safePut(new RenderEvent.FinalizeMessage());
            dispatchHook(HookEvent.SessionResume, sessionPayload(HookEvent.SessionResume));
        } catch (IOException e) {
            safePut(new RenderEvent.AddSystemMessage("[恢复会话失败: " + e.getMessage() + "]"));
            safePut(new RenderEvent.FinalizeMessage());
        } finally {
            sessionLock.unlock();
            resuming = false;
        }
    }

    private static List<Message> withoutTrailingReminder(List<Message> messages, String reminder) {
        if (reminder == null || messages.isEmpty()) {
            return messages;
        }
        Message last = messages.get(messages.size() - 1);
        if (reminder.equals(last.content())) {
            return List.copyOf(messages.subList(0, messages.size() - 1));
        }
        return messages;
    }

    private int contextWindow() {
        for (ProviderConfig providerConfig : config.providers()) {
            if (modelName.equals(providerConfig.model())) {
                return ContextWindowDefaults.resolve(providerConfig.protocol(), providerConfig.contextWindow());
            }
        }
        String protocol = provider != null ? provider.protocol() : "";
        return ContextWindowDefaults.resolve(protocol, null);
    }

    private boolean handleCommand(String rawInput) {
        String trimmed = rawInput.trim();
        if (trimmed.isEmpty()) return false;
        String body = trimmed.substring(1).trim();
        String[] parts = body.split("\\s+", 2);
        String cmdName = parts[0].toLowerCase();
        String args = parts.length > 1 ? parts[1] : null;
        var found = commandRegistry.find(cmdName);
        if (found.isEmpty()) {
            deltaBuffer.forceFlush();
            safePut(new RenderEvent.AddSystemMessage(
                "未知命令: /" + cmdName + "。输入 /help 查看可用命令"));
            safePut(new RenderEvent.FinalizeMessage());
            return false;
        }
        var def = found.get();
        var kind = def.metadata().kind();
        if (kind != com.lavendercode.core.command.CommandKind.LOCAL && currentLoop != null) {
            safePut(new RenderEvent.AddSystemMessage("[请等待当前任务完成]"));
            safePut(new RenderEvent.FinalizeMessage());
            return false;
        }
        try {
            String result = def.handler().execute(commandContext, args);
            if (result != null && kind == com.lavendercode.core.command.CommandKind.PROMPT) {
                commandContext.injectUserMessage(result);
                if (def.metadata().description() != null
                    && def.metadata().description().contains("[skill]")) {
                    safePut(new RenderEvent.AddSystemMessage(
                        "Successfully loaded skill: " + def.metadata().name()));
                    safePut(new RenderEvent.FinalizeMessage());
                }
            }
        } catch (Exception e) {
            safePut(new RenderEvent.AddSystemMessage(
                "[命令执行异常: " + e.getMessage() + "]"));
            safePut(new RenderEvent.FinalizeMessage());
        }
        return kind == com.lavendercode.core.command.CommandKind.UI
            && def.metadata().name().equals("exit");
    }

    void handleCompact() {
        sessionLock.lock();
        try {
            List<ToolDefinition> toolDefs = ToolDescriptionEnhancer.enhance(
                modeManager.getToolDefinitions(options.toolSystemEnabled()));
            var result = contextManager.runCompaction(CompactTrigger.MANUAL, toolDefs);
            tokenAccumulator.ledger().summary(result.summaryUsage());
            if (result.success()) {
                safePut(new RenderEvent.AddSystemMessage(
                    "[手动压缩完成，估算 " + result.tokensBefore() + " → " + result.tokensAfter() + " tokens"
                        + result.summaryUsage().description() + "]"));
            } else if (result.error() != null) {
                safePut(new RenderEvent.AddSystemMessage("[压缩失败: " + result.error() + result.summaryUsage().description() + "]"));
            }
            safePut(new RenderEvent.FinalizeMessage());
        } finally {
            sessionLock.unlock();
        }
    }

    void resetSessionApprovals() {
        permissionPipeline.resetSessionApprovals();
    }

    void resetTaskProgress() {
        taskProgress = null;
    }

    void handleShutdown() {
        permissionPipeline.revokeSessionApprovals();
        if (leadMailWatcher != null) {
            leadMailWatcher.close();
            leadMailWatcher = null;
        }
        dispatchHook(HookEvent.SessionEnd, sessionPayload(HookEvent.SessionEnd));
        if (currentLoop != null) {
            currentLoop.cancel();
        }
        var worker = loopThread;
        if (worker != null) {
            try {
                worker.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        stopTimer();
        deltaBuffer.clear();
        drainRenderQueue();
        safePut(new RenderEvent.Shutdown());
    }

    private void drainRenderQueue() {
        renderQueue.drainTo(new java.util.ArrayList<>());
    }

    private synchronized void startTimer() {
        if (timerScheduler.isShutdown()) {
            return;
        }
        final ResponseTimer timer = new ResponseTimer();
        timer.start();
        this.currentTimer = timer;
        try {
            this.timerTask = timerScheduler.scheduleAtFixedRate(() -> publishTimerTick(timer), 1, 1, TimeUnit.SECONDS);
        } catch (RejectedExecutionException ignored) {
            // Scheduler may already be shut down during test teardown
        }
    }

    private synchronized void publishTimerTick(ResponseTimer timer) {
        if (currentTimer != timer) return;
        int tokens = tokenAccumulator.getTotal();
        safePut(new RenderEvent.StatusUpdate(
            modeManager.displayLabel(), modelName, "处理中 (" + timer.elapsedSeconds() + "s)", tokens));
    }

    private synchronized long stopTimer() {
        if (timerTask != null) {
            timerTask.cancel(false);
            timerTask = null;
        }
        ResponseTimer timer = currentTimer;
        currentTimer = null;
        if (timer == null) return 0;
        timer.stop();
        return timer.elapsedSeconds();
    }

    void safePut(RenderEvent event) {
        try {
            renderQueue.put(event);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}

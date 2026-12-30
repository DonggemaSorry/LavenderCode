package com.lavendercode;

import com.lavendercode.chat.session.InMemorySessionManager;
import com.lavendercode.chat.session.PersistingSessionManager;
import com.lavendercode.chat.session.SessionCleanup;
import com.lavendercode.chat.session.SessionManager;
import com.lavendercode.chat.session.SessionTranscriptWriter;
import com.lavendercode.chat.terminal.ProviderSelector;
import com.lavendercode.chat.terminal.TerminalChatApplication;
import com.lavendercode.chat.terminal.Theme;
import com.lavendercode.core.config.ConfigLoader;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.config.Options;
import com.lavendercode.core.config.ProviderConfig;
import com.lavendercode.core.context.ContextBootstrap;
import com.lavendercode.core.context.ContextManager;
import com.lavendercode.core.context.SessionHandle;
import com.lavendercode.core.mcp.McpBootstrap;
import com.lavendercode.core.mcp.McpSessionManager;
import com.lavendercode.core.mcp.McpShutdownHook;
import com.lavendercode.core.memory.MemoryService;
import com.lavendercode.core.prompt.InstructionLoader;
import com.lavendercode.core.provider.LlmProvider;
import com.lavendercode.core.provider.ProviderRegistry;
import com.lavendercode.core.tool.*;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;

import java.nio.file.Path;

public class LavenderCode {

    public static void main(String[] args) throws Exception {
        Path configPath = Path.of("config.yaml");
        boolean explicitConfig = false;
        boolean trustProject = false;

        for (int i = 0; i < args.length; i++) {
            if ("--config".equals(args[i])) {
                if (i + 1 == args.length || args[i + 1].isBlank() || args[i + 1].startsWith("--")) {
                    System.err.println("--config 需要指定配置文件路径");
                    System.exit(2);
                    return;
                }
                configPath = Path.of(args[++i]);
                explicitConfig = true;
            } else if ("--trust-project".equals(args[i])) {
                trustProject = true;
            }
        }

        Path projectRoot = Path.of("").toAbsolutePath().normalize();
        if (!trustProject && !StartupTrust.confirm(projectRoot, explicitConfig)) {
            System.exit(2);
            return;
        }

        LlmConfig config;
        try {
            config = ConfigLoader.load(configPath);
        } catch (Exception e) {
            System.err.println("Failed to load configuration: " + e.getMessage());
            if (!java.nio.file.Files.exists(configPath)) {
                System.err.println("Run: copy config.yaml.example config.yaml");
                System.err.println("Then edit config.yaml with your API key.");
            }
            System.exit(1);
            return;
        }

        Terminal terminal = TerminalBuilder.builder()
            .name("LavenderCode")
            .system(true)
            .build();

        ProviderConfig selectedProvider;
        if (config.providers().size() == 1) {
            selectedProvider = config.providers().get(0);
        } else {
            selectedProvider = ProviderSelector.select(terminal, config.providers());
        }

        config = config.withPrimary(selectedProvider);
        String providerName = selectedProvider.name() != null
            ? selectedProvider.name()
            : selectedProvider.protocol() + "-" + selectedProvider.model();

        // Register tools with configured limits
        Options opts = config.options();
        if (opts.toolSystemEnabled()) {
            ToolRegistry.register(new ReadFileTool(opts.readFileMaxLines()));
            ToolRegistry.register(new WriteFileTool());
            ToolRegistry.register(new EditFileTool());
            ToolRegistry.register(new ExecuteCommandTool(opts.commandExecutionEnabled(),
                opts.commandTimeoutSeconds(), opts.commandOutputMaxChars()));
            ToolRegistry.register(new GlobTool(opts.searchMaxResults()));
            ToolRegistry.register(new GrepTool(opts.searchMaxResults()));
        }

        SessionCleanup.startBackground(projectRoot.resolve(".lavendercode/sessions"));
        String instructions = InstructionLoader.load(projectRoot);
        MemoryService memoryService = new MemoryService(projectRoot, Path.of(System.getProperty("user.home")));
        memoryService.loadIndex();
        McpSessionManager mcpSessions = new McpSessionManager();
        McpShutdownHook.register(mcpSessions);
        try {
            if (opts.toolSystemEnabled()) McpBootstrap.discoverAndRegister(projectRoot, mcpSessions);

            LlmProvider provider = ProviderRegistry.get(selectedProvider.protocol());
            SessionManager inner = new InMemorySessionManager();
            SessionHandle handle = ContextBootstrap.create(
                projectRoot, selectedProvider, inner, provider, config, null);
            SessionTranscriptWriter writer = SessionTranscriptWriter.open(handle.paths().conversationJsonl());
            SessionManager sessionManager = new PersistingSessionManager(inner, writer, selectedProvider.model());
            ContextManager contextManager = handle.contextManager();

            com.lavendercode.core.skill.SkillCatalog skillCatalog =
                new com.lavendercode.core.skill.SkillCatalog();
            skillCatalog.loadCatalog(projectRoot);

            // NetworkOrchestrator registers agent tools with the live permission pipeline and task manager.
            TerminalChatApplication app = new TerminalChatApplication(
                sessionManager, provider,
                providerName, selectedProvider.model(), config,
                Theme.dark(),
                projectRoot,
                contextManager,
                handle,
                writer,
                instructions,
                memoryService,
                skillCatalog
            );
            app.run(terminal);
        } finally {
            McpShutdownHook.closeAll(mcpSessions);
        }
    }
}

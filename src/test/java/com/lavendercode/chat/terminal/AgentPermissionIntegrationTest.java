package com.lavendercode.chat.terminal;

import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.permission.*;
import com.lavendercode.core.provider.*;
import com.lavendercode.core.subagent.AgentCatalog;
import com.lavendercode.core.subagent.SubAgentServices;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.team.TeamManager;
import com.lavendercode.core.team.TeammateContext;
import com.lavendercode.core.tool.*;
import com.lavendercode.core.worktree.ProcessGitCli;
import com.lavendercode.core.worktree.WorktreeManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.assertThat;

class AgentPermissionIntegrationTest {
    @TempDir Path root;
    private final List<HitlRequest> approvals = new ArrayList<>();
    private TeamManager teams;
    private String previousBackend;

    @BeforeEach void setUp() {
        previousBackend = System.setProperty("LAVENDERCODE_TEAM_BACKEND", "in-process");
        ToolRegistry.clear();
        var tasks = new TaskManager();
        teams = new TeamManager(root, null, tasks, null);
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        var services = new SubAgentServices(catalog, new ReplyProvider(), null, null, root);
        List<Tool> tools = List.of(new AgentTool(services), new TaskListTool(tasks),
            new TaskGetTool(tasks), new TaskStopTool(tasks), new SendMessageTool(tasks, services),
            new TeamCreateTool(teams), new TeamDeleteTool(teams), new TeamSendMessageTool(teams),
            new TeamTaskCreateTool(teams), new TeamTaskGetTool(teams), new TeamTaskListTool(teams),
            new TeamTaskUpdateTool(teams));
        tools.forEach(ToolRegistry::register);
    }

    @AfterEach void tearDown() {
        ToolRegistry.clear();
        TeammateContext.clear();
        if (previousBackend == null) System.clearProperty("LAVENDERCODE_TEAM_BACKEND");
        else System.setProperty("LAVENDERCODE_TEAM_BACKEND", previousBackend);
    }

    private BatchingToolExecutor executor(HitlChoice answer, PermissionRule... rules) {
        var pipeline = PermissionPipeline.create(new PermissionConfig(List.of(rules), PermissionMode.DEFAULT),
            () -> PermissionMode.DEFAULT, (request, cancel) -> { approvals.add(request); return answer; });
        return new BatchingToolExecutor(10, 10, pipeline, root);
    }

    private ToolResult call(BatchingToolExecutor exec, String name, Map<String,Object> parameters) {
        return exec.execute(List.of(new ToolCall("call", name, parameters)), e -> {}, new AtomicBoolean()).getFirst();
    }

    @Test void escAdoptionReleasesForegroundAndTaskStopStillCancelsTheWorker() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var tracker = new com.lavendercode.core.subagent.ForegroundSubAgentTracker();
        var tasks = new TaskManager();
        var finished = new CountDownLatch(1);
        tasks.subscribeDone(ignored -> finished.countDown());
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        var provider = new ReplyProvider() {
            @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                started.countDown();
                try { release.await(10, TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return events(new StreamEvent.ToolCallEnd("w", "write_file", Map.of("path", "x", "content", "late")),
                    new StreamEvent.StreamComplete());
            }
        };
        var services = new SubAgentServices(catalog, provider, null, root, new com.lavendercode.core.config.Options(),
            null, (req, flag) -> HitlChoice.ALLOW_ONCE, tasks, null, tracker, List::of);
        ToolRegistry.register(new AgentTool(services));
        ToolRegistry.register(new WriteFileTool());
        var call = new java.util.concurrent.FutureTask<>(() -> call(executor(HitlChoice.ALLOW_ONCE), "Agent",
            Map.of("description", "fix", "prompt", "work", "subagent_type", "general-purpose")));
        Thread.startVirtualThread(call);
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            var taskId = tracker.adoptToBackground(tasks, "esc");
            assertThat(taskId).isNotNull();
            assertThat(tracker.adoptToBackground(tasks, "duplicate")).isNull();
            assertThat(call.get(2, TimeUnit.SECONDS).content()).contains(taskId);
            assertThat(tasks.get(taskId).cancelFlag()).isFalse();
            tasks.stop(taskId);
            release.countDown();
            assertThat(finished.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(tasks.get(taskId).status()).isEqualTo(com.lavendercode.core.task.TaskStatus.CANCELLED);
            assertThat(root.resolve("x")).doesNotExist();
        } finally {
            release.countDown();
        }
    }

    @Test void approvedAgentRunsAndReadOnlyTaskQueriesDoNotAsk() {
        var exec = executor(HitlChoice.ALLOW_ONCE);
        var result = call(exec, "Agent", Map.of("description","inspect files","prompt","inspect","subagent_type","explore"));
        assertThat(result.success()).as(result.toString()).isTrue();
        assertThat(result.content()).isEqualTo("inspected");
        assertThat(call(exec, "TaskList", Map.of()).success()).isTrue();
        assertThat(call(exec, "TaskGet", Map.of("task_id","missing")).errorCategory()).isEqualTo("NOT_FOUND");
        assertThat(approvals).extracting(HitlRequest::toolName).containsExactly("Agent");
        assertThat(approvals.getFirst().detail()).contains("explore", "inspect files");
    }

    @Test void teamSpawnUsesTheRoleThatWillActuallyRunForPermissionRules() {
        var exec = executor(HitlChoice.ALLOW_ONCE,
            PermissionRule.parse("Agent(=general-purpose)", PermissionRule.Effect.DENY));
        var base = Map.<String,Object>of("prompt","check", "description","task");
        assertThat(ToolMetadata.from(new ToolCall("a", "Agent",base),root).matchKey()).isEqualTo("fork");
        var teammate = new HashMap<>(base);
        teammate.put("teamName", "demo");
        var result = call(exec, "Agent",teammate);
        assertThat(result.errorCategory()).isEqualTo("PERMISSION_DENIED");
        assertThat(result.errorDetail()).contains("source=RULE");
        assertThat(approvals).isEmpty();
        teammate.put("subagent_type","explore");
        assertThat(ToolMetadata.from(new ToolCall("b","Agent",teammate),root).matchKey()).isEqualTo("explore");
    }

    @Test void permissionRulesAndUserDenialPreventTeamCreation() {
        var exec = executor(HitlChoice.DENY, PermissionRule.parse("TeamCreate(=protected)", PermissionRule.Effect.DENY));
        assertThat(call(exec,"TeamCreate",Map.of("teamName","protected")).errorDetail()).contains("source=RULE");
        assertThat(approvals).isEmpty();
        assertThat(call(exec,"TeamCreate",Map.of("teamName","demo")).errorDetail()).contains("source=USER");
        assertThat(approvals.getFirst().detail()).contains("demo");
        assertThat(teams.get("demo")).isEmpty();
    }

    @Test void teammateKeepsItsTeamAcrossBothAsyncBoundariesAndCannotActAsLead() {
        var exec = executor(HitlChoice.ALLOW_ONCE);
        assertThat(call(exec,"TeamCreate",Map.of("teamName","demo")).success()).isTrue();
        assertThat(call(exec,"TeamCreate",Map.of("teamName","other")).success()).isTrue();
        TeammateContext.set(new TeammateContext("demo","worker","id",false));
        assertThat(call(exec,"TeamTaskCreate",Map.of("title","verify")).success()).isTrue();
        assertThat(call(exec,"TeamTaskList",Map.of()).content()).contains("verify");
        assertThat(call(exec,"TeamTaskList",Map.of("teamName","other")).errorCategory()).isEqualTo("PERMISSION_DENIED");
        assertThat(call(exec,"TeamDelete",Map.of("teamName","demo")).errorCategory()).isEqualTo("PERMISSION_DENIED");
        assertThat(teams.get("demo")).isPresent();
        TeammateContext.clear();
        assertThat(call(exec,"TeamTaskList",Map.of("teamName","other")).content()).doesNotContain("verify");
        assertThat(approvals).extracting(HitlRequest::toolName)
            .containsExactly("TeamCreate","TeamCreate","TeamTaskCreate");
    }

    @Test void validatesAllAgentToolSchemasBeforeApprovalAndKeepsUnknownToolsDenied() {
        var cases = Map.<String,Map<String,Object>>ofEntries(
            Map.entry("Agent",Map.of("description","job","prompt","check")),
            Map.entry("TaskList",Map.of()), Map.entry("TaskGet", Map.of("task_id","t")),
            Map.entry("TaskStop",Map.of("task_id","t")), Map.entry("SendMessage",Map.of("name","n","message","work")),
            Map.entry("TeamCreate",Map.of("teamName","a")), Map.entry("TeamDelete",Map.of("teamName","a","force",true)),
            Map.entry("TeamSendMessage",Map.of("teamName","a","to","worker","message","hi")),
            Map.entry("TeamTaskCreate",Map.of("teamName","a","title","create","blockedBy",List.of("b"))),
            Map.entry("TeamTaskGet",Map.of("teamName","a","taskId","t")),
            Map.entry("TeamTaskList",Map.of("teamName","a")),
            Map.entry("TeamTaskUpdate",Map.of("teamName","a","taskId","t","status","completed")));
        cases.forEach((name, params) -> {
            var ctx = ToolMetadata.from(new ToolCall("1", name, params), root);
            assertThat(ctx.parseFailed()).as(name).isFalse();
            boolean read = Set.of("TaskList","TaskGet","TeamTaskList","TeamTaskGet").contains(name);
            assertThat(ctx.category()).isEqualTo(read ? ToolCategory.READ_ONLY : ToolCategory.COMMAND);
            assertThat(ToolRegistry.get(name).isReadOnly()).isEqualTo(read);
        });
        var exec = executor(HitlChoice.ALLOW_ONCE);
        for (var invalid : List.of(
            new ToolCall("1","Agent",Map.of("prompt","job")),
            new ToolCall("2","TaskStop",Map.of("task_id"," ")),
            new ToolCall("3","TeamDelete",Map.of("teamName","a","force","yes")),
            new ToolCall("4","TeamTaskCreate",Map.of("title","x","teamName","a","blockedBy",List.of(1))),
            new ToolCall("5","Agent",Map.of("prompt","x","description","test","model","oops")),
            new ToolCall("6","TaskList",Map.of("extra","y")),
            new ToolCall("7","TeamCreate",Map.of("teamName","..")),
            new ToolCall("8","TeamCreate",Map.of("teamName","a"),"invalid JSON"))) {
            var r = exec.execute(List.of(invalid), e -> {}, new AtomicBoolean()).getFirst();
            assertThat(r.errorDetail()).as(invalid.name()).contains("source=PARSE");
        }
        assertThat(approvals).isEmpty();
        assertThat(ToolMetadata.from(new ToolCall("1","TeamUnknown",Map.of()), root).parseFailed()).isTrue();
    }

    @Test void teamTaskDependenciesAreExportedAsArraysOfStrings() {
        var defs = ToolRegistry.export();
        int arrays = 0;
        for (var tool : defs) {
            if (!tool.name().startsWith("TeamTask")) continue;
            var props = (Map<?, ?>) tool.parameters().get("properties");
            for (Object value : props.values()) {
                var property = (Map<?, ?>) value;
                if (!"array".equals(property.get("type"))) continue;
                arrays++;
                assertThat(property.get("items")).isEqualTo(Map.of("type", "string"));
            }
        }
        assertThat(arrays).isEqualTo(5);
    }

    @Test void teammateCannotGainLeadPrivilegesByUsingTheReservedDisplayName() {
        var exec = executor(HitlChoice.ALLOW_ONCE);
        assertThat(call(exec,"TeamCreate",Map.of("teamName","demo")).success()).isTrue();
        TeammateContext.set(new TeammateContext("demo","lead","teammate-id",false));
        var result = call(exec, "TeamSendMessage", Map.of("to","lead", "type","plan_approval_response",
            "payload", Map.of("approve",true)));
        assertThat(result.errorCategory()).isEqualTo("FORBIDDEN");
    }

    @Test void stoppingAFollowupPreventsFurtherToolCalls() throws Exception {
        var tasks = teams.taskManager();
        var finished = new java.util.concurrent.LinkedBlockingQueue<String>();
        tasks.subscribeDone(task -> finished.add(task.id()));
        var id = tasks.launch(() -> "ready", "original", List.of(new Message(Role.USER, "original")));
        assertThat(finished.poll(10, TimeUnit.SECONDS)).isEqualTo(id);
        var started = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var provider = new ReplyProvider() {
            int round;
            @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                if (++round > 1) return super.streamChat(history, config);
                started.countDown();
                try {
                    if (!proceed.await(10, TimeUnit.SECONDS)) throw new AssertionError("Stop not requested");
                } catch (InterruptedException e) { throw new AssertionError(e); }
                return events(new StreamEvent.ToolCallEnd("late", "write_file",
                    Map.of("path","late.txt","content","late write")), new StreamEvent.StreamComplete());
            }
        };
        var services = new SubAgentServices(new AgentCatalog(), provider, null, null, root);
        ToolRegistry.register(new WriteFileTool());
        ToolRegistry.register(new SendMessageTool(tasks, services));
        var exec = executor(HitlChoice.ALLOW_ONCE);
        var followup = call(exec, "SendMessage", Map.of("name","original","message","continue"));
        assertThat(followup.success()).as(followup.toString()).isTrue();
        String next = new com.fasterxml.jackson.databind.ObjectMapper().readTree(followup.content()).get("task_id").asText();
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(call(exec,"TaskStop", Map.of("task_id",next)).success()).isTrue();
        } finally {
            proceed.countDown();
        }
        assertThat(finished.poll(10, TimeUnit.SECONDS)).isEqualTo(next);
        assertThat(root.resolve("late.txt")).doesNotExist();
    }

    @Test void stoppingARealTeammatePreventsItsNextWriteInTheWorktree() throws Exception {
        var git = new ProcessGitCli();
        git.run(root, List.of("init"));
        Files.writeString(root.resolve("marker.txt"), "tracked");
        git.run(root, List.of("add","marker.txt"));
        git.run(root, List.of("-c","user.name=fixture", "-c","user.email=test@example.invalid",
            "commit","-m","fixture"));
        var worktrees = new WorktreeManager(root, git);
        var tasks = teams.taskManager();
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        var readComplete = new CountDownLatch(1);
        var proceed = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        tasks.subscribeDone(done -> finished.countDown());
        var replies = new ArrayList<ToolResult>();
        var provider = new ReplyProvider() {
            int round;
            @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
                if (++round == 1) return events(
                    new StreamEvent.ToolCallEnd("a","read_file",Map.of("path","marker.txt")),
                    new StreamEvent.ToolCallEnd("b","TeamTaskList",Map.of()), new StreamEvent.StreamComplete());
                if (round > 2) return super.streamChat(history, config);
                history.stream().flatMap(m -> m.toolResults().stream()).forEach(replies::add);
                readComplete.countDown();
                try {
                    if (!proceed.await(20, TimeUnit.SECONDS)) throw new AssertionError("Stop not requested");
                } catch (InterruptedException e) { throw new AssertionError(e); }
                return events(new StreamEvent.ToolCallEnd("c", "write_file",
                    Map.of("path","marker.txt","content","late write")), new StreamEvent.StreamComplete());
            }
        };
        var services = new SubAgentServices(catalog, provider, null, root, new com.lavendercode.core.config.Options(),
            null, (req, flag) -> HitlChoice.ALLOW_ONCE, tasks, null, null, List::of, worktrees);
        ToolRegistry.register(new AgentTool(services, teams));
        ToolRegistry.register(new ReadFileTool(10));
        ToolRegistry.register(new WriteFileTool());
        var exec = executor(HitlChoice.ALLOW_ONCE);
        assertThat(call(exec,"TeamCreate",Map.of("teamName","workers")).success()).isTrue();
        var spawn = call(exec, "Agent", Map.of("teamName","workers","name","worker","prompt","inspect",
            "description","read and wait"));
        assertThat(spawn.success()).as(spawn.toString()).isTrue();
        var member = teams.get("workers").orElseThrow().findMember("worker").orElseThrow();
        try {
            assertThat(readComplete.await(20, TimeUnit.SECONDS)).isTrue();
            assertThat(replies).hasSize(2).allMatch(ToolResult::success);
            assertThat(replies.getFirst().content()).contains("tracked");
            assertThat(replies.getLast().content()).contains("no tasks");
            assertThat(call(exec,"TaskStop", Map.of("task_id",member.agentId())).success()).isTrue();
        } finally {
            proceed.countDown();
        }
        assertThat(finished.await(20,TimeUnit.SECONDS)).isTrue();
        assertThat(tasks.get(member.agentId()).status()).isEqualTo(com.lavendercode.core.task.TaskStatus.CANCELLED);
        assertThat(member.worktreePath().resolve("marker.txt")).hasContent("tracked");
        assertThat(root.resolve("marker.txt")).hasContent("tracked");
    }

    @Test void resumingATeammateRetainsItsRoleAndDeliversApprovalBeforeTheFirstRound() throws Exception {
        var team = teams.create("demo", "");
        var catalog = new AgentCatalog();
        catalog.loadBuiltinFromClasspath();
        var visible = new java.util.concurrent.LinkedBlockingQueue<List<String>>();
        var finished = new java.util.concurrent.LinkedBlockingQueue<String>();
        teams.taskManager().subscribeDone(task -> finished.add(task.id()));
        var provider = new ReplyProvider() {
            @Override public StreamEventIterator streamChat(List<Message> history, LlmConfig config,
                                                            List<ToolDefinition> defs) {
                visible.add(defs.stream().map(ToolDefinition::name).toList());
                return super.streamChat(history, config);
            }
        };
        var services = new SubAgentServices(catalog, provider, null, null, root);
        ToolRegistry.register(new ReadFileTool(5));
        ToolRegistry.register(new WriteFileTool());
        ToolRegistry.register(new TeamSendMessageTool(teams, new DefaultTeammateResumeHandler(teams, services)));
        var exec = executor(HitlChoice.ALLOW_ONCE);
        for (String name : List.of("reader", "waiting", "approved")) {
            var role = name.equals("reader") ? "explore" : "general-purpose";
            team.addMember(new com.lavendercode.core.team.TeammateInfo(name, "old-" + name, role, "",
                root, "branch", com.lavendercode.core.team.BackendType.IN_PROCESS, "", false,
                !name.equals("reader"), root.resolve("session-" + name)));
            Map<String,Object> args = new HashMap<>(Map.of("teamName","demo", "to",name,
                "message","inspect", "summary","next task"));
            if (name.equals("approved")) {
                args.put("type", "plan_approval_response");
                args.put("payload", Map.of("approve",true));
            }
            var result = call(exec, "TeamSendMessage", args);
            assertThat(result.success()).as(result.toString()).isTrue();
            var member = team.findMember(name).orElseThrow();
            assertThat(finished.poll(8, java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(member.agentId());
            var defs = visible.remove();
            assertThat(defs).contains("read_file", "TeamSendMessage");
            if (name.equals("approved")) assertThat(defs).contains("write_file");
            else assertThat(defs).doesNotContain("write_file");
            assertThat(team.findMember(name).orElseThrow().isEffectivelyActive()).isFalse();
        }
    }

    private static class ReplyProvider implements LlmProvider {
        public String protocol() { return "test"; }
        public StreamEventIterator streamChat(List<Message> history, LlmConfig config) {
            return events(new StreamEvent.ContentDelta("inspected"), new StreamEvent.StreamComplete());
        }
        static StreamEventIterator events(StreamEvent... items) {
            var events = List.of(items).iterator();
            return new StreamEventIterator() {
                public boolean hasNext() { return events.hasNext(); }
                public StreamEvent next() { return events.next(); }
                public void close() {}
            };
        }
    }
}

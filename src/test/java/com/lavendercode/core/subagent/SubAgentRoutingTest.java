package com.lavendercode.core.subagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.lavendercode.core.config.LlmConfig;
import com.lavendercode.core.openai.OpenAIProvider;
import com.lavendercode.core.task.*;
import com.lavendercode.core.team.*;
import com.lavendercode.core.worktree.Worktree;
import com.lavendercode.core.worktree.WorktreeManager;
import com.lavendercode.chat.terminal.DefaultTeammateResumeHandler;
import com.lavendercode.core.tool.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import okhttp3.mockwebserver.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubAgentRoutingTest {
    @TempDir Path root;
    private final MockWebServer server = new MockWebServer();
    private final OpenAIProvider provider = new OpenAIProvider();
    private final AgentCatalog catalog = new AgentCatalog();
    private final TaskManager tasks = new TaskManager();
    private final ObjectMapper yaml = new ObjectMapper(new YAMLFactory());
    private String previousBackend;

    @BeforeEach void setup() throws Exception {
        previousBackend = System.setProperty("LAVENDERCODE_TEAM_BACKEND", "in-process");
        server.start();
        catalog.loadBuiltinFromClasspath();
        ToolRegistry.clear();
        ToolRegistry.register(new ReadFileTool());
        ToolRegistry.register(new WriteFileTool());
        for (int i=0; i<4; i++) server.enqueue(new MockResponse()
            .setHeader("Content-Type","text/event-stream")
            .setBody("data: {\"choices\":[{\"delta\":{\"content\":\"OK\"},\"finish_reason\":\"stop\"}]}\n\ndata: [DONE]\n\n"));
    }

    @AfterEach void close() throws Exception {
        if (previousBackend == null) System.clearProperty("LAVENDERCODE_TEAM_BACKEND");
        else System.setProperty("LAVENDERCODE_TEAM_BACKEND",previousBackend);
        ToolRegistry.clear();
        provider.close();
        server.shutdown();
    }

    private LlmConfig config(String route) throws Exception {
        return yaml.readValue("""
            providers:
              - {name: main, protocol: openai, model: parent, base_url: '%s', api_key: parent-key}
              - {name: fast, protocol: openai, model: small, base_url: '%s', api_key: child-key}
            options:
              max_tokens: 1024
              system_prompt: Parent constraints.
            %s
            """.formatted(server.url("/parent"), server.url("/fast"),route), LlmConfig.class);
    }
    private SubAgentServices services(LlmConfig c) {
        return new SubAgentServices(catalog,provider,c,root,c.options(),null,null,tasks,
            null,new ForegroundSubAgentTracker(),List::of);
    }
    private JsonNode body(String endpoint, String key) throws Exception {
        var request = server.takeRequest(3,TimeUnit.SECONDS);
        assertThat(request).isNotNull();
        assertThat(request.getPath()).startsWith("/"+endpoint+"/");
        assertThat(request.getHeader("Authorization")).isEqualTo("Bearer "+key);
        return new ObjectMapper().readTree(request.getBody().readUtf8());
    }
    private void checkExplore(JsonNode body, String model) {
        assertThat(body.path("model").asText()).isEqualTo(model);
        assertThat(body.at("/messages/0/role").asText()).isEqualTo("system");
        assertThat(body.at("/messages/0/content").asText()).contains("Parent constraints.","read-only exploration");
        assertThat(body.path("tools").toString()).contains("read_file").doesNotContain("write_file");
    }

    @Test void missingAliasUsesSelectedParentAndStillSendsRoleInstructions() throws Exception {
        var cfg=config("");
        SubAgentLauncher.runDefinedInline(services(cfg),catalog.resolve("explore"),"look",new AtomicBoolean());
        checkExplore(body("parent","parent-key"),"parent");
    }
    @Test void mappedModelUsesItsOwnEndpointCredentialsAndDoesNotMutateParent() throws Exception {
        var cfg=config("subagent_models: {haiku: fast}");
        var svc=services(cfg);
        SubAgentLauncher.runDefinedInline(svc,catalog.resolve("explore"),"look",new AtomicBoolean());
        checkExplore(body("fast","child-key"),"small");
        SubAgentLauncher.runDefinedInline(svc,catalog.resolve("plan"),"plan",new AtomicBoolean());
        var parent=body("parent","parent-key");
        assertThat(parent.at("/messages/0/content").asText()).contains("planning sub-agent").doesNotContain("read-only exploration");
        assertThat(cfg.options().systemPrompt()).isEqualTo("Parent constraints.");
        assertThat(cfg.providers().getFirst().model()).isEqualTo("parent");
    }
    @Test void followupRetainsTheModelRoleAndReadOnlyToolList() throws Exception {
        var svc=services(config("subagent_models: {haiku: fast}"));
        var finished = new LinkedBlockingQueue<BackgroundTask>();
        tasks.subscribeDone(finished::add);
        var start=new AgentTool(svc).execute(Map.of("name","reader","description","list",
            "prompt","look","subagent_type","explore","run_in_background",true));
        assertThat(start.success()).isTrue();
        assertThat(finished.poll(5,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        checkExplore(body("fast","child-key"),"small");
        var followup=new SendMessageTool(tasks,svc).execute(Map.of("name","reader","message","next"));
        assertThat(followup.success()).isTrue();
        assertThat(finished.poll(5,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        var second=body("fast","child-key");
        checkExplore(second,"small");
        assertThat(second.path("messages").toString()).contains("look","next");
    }
    @Test void userRequestIsNeverPromotedToASystemInstructionForForks() throws Exception {
        var cfg=config("");
        SubAgentLauncher.runFork(services(cfg),"USER_DATA",List.of(),new AtomicBoolean());
        var body=body("parent","parent-key");
        assertThat(body.at("/messages/0/content").asText()).doesNotContain("USER_DATA");
        assertThat(body.at("/messages/1/content").asText()).contains("USER_DATA");
    }
    @Test void configuredButUnavailableRouteFailsBeforeAnyModelCall() {
        assertThatThrownBy(() -> config("subagent_models: {haiku: notConfigured}"))
            .hasMessageContaining("notConfigured").hasMessageNotContaining("parent-key");
        assertThat(server.getRequestCount()).isZero();
    }
    @Test void teamFollowupMustUseItsOwnMembershipAndWorktree() throws Exception {
        var svc=services(config(""));
        var done=new CompletableFuture<BackgroundTask>();
        tasks.subscribeDone(done::complete);
        var backend=new com.lavendercode.core.team.InProcessBackend(tasks);
        backend.spawn(new com.lavendercode.core.team.SpawnRequest("qa","reader","",root,root,
            "explore","haiku","review",false,()->"ok"));
        assertThat(done.get(3,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        var result=new SendMessageTool(tasks,svc).execute(Map.of("name","reader","message","next"));
        assertThat(result.success()).isFalse();
        assertThat(result.summary()).contains("TeamSendMessage");
        assertThat(server.getRequestCount()).isZero();
    }
    @Test void selectingSecondProviderAffectsInheritedRoleWithoutChangingInitialOrder() throws Exception {
        var original = config("");
        var selected = original.withPrimary(original.providers().get(1));
        SubAgentLauncher.runDefinedInline(services(selected),catalog.resolve("plan"),"read",new AtomicBoolean());
        var body = body("fast","child-key");
        assertThat(body.path("model").asText()).isEqualTo("small");
        assertThat(body.at("/messages/0/content").asText()).contains("planning sub-agent");
        assertThat(original.providers().getFirst().name()).isEqualTo("main");
    }
    @Test void customAliasIsBoundOnlyThroughAnExplicitMapping() throws Exception {
        var def = AgentDefinitionParser.parse("""
            ---
            name: reviewer
            description: reviewer
            model: alias:review
            ---
            Check invariants.
            """,AgentCatalog.Source.PROJECT);
        var cfg=config("subagent_models: {review: fast}");
        SubAgentLauncher.runDefinedInline(services(cfg),def,"review",new AtomicBoolean());
        assertThat(body("fast","child-key").at("/messages/0/content").asText()).contains("Check invariants.");
    }

    @Test void explicitAgentModelOverridesTheDefaultAndFollowsTheBackgroundTask() throws Exception {
        var svc = services(config("subagent_models: {sonnet: fast}"));
        var finished = new LinkedBlockingQueue<BackgroundTask>();
        tasks.subscribeDone(finished::add);
        var start = new AgentTool(svc).execute(Map.of("name","reader","description","list",
            "prompt","look","subagent_type","plan","model","sonnet","run_in_background",true));
        assertThat(start.success()).isTrue();
        assertThat(finished.poll(10,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        assertThat(body("fast","child-key").path("model").asText()).isEqualTo("small");
        var next = new SendMessageTool(tasks,svc).execute(Map.of("name","reader","message","again"));
        assertThat(next.success()).isTrue();
        assertThat(finished.poll(10,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        var second = body("fast","child-key");
        assertThat(second.at("/messages/0/content").asText()).contains("planning sub-agent");
        assertThat(second.path("messages").toString()).contains("look","again");
    }

    @Test void arbitraryAgentModelCannotSilentlySwitchOrInherit() throws Exception {
        var result = new AgentTool(services(config(""))).execute(Map.of("description","list",
            "prompt","look","subagent_type","plan","model","not-approved"));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCategory()).isEqualTo("VALIDATION");
        assertThat(server.getRequestCount()).isZero();
    }

    @Test void teamMemberKeepsRoleModelAndConversationWhenAskedToContinue() throws Exception {
        var cfg = config("subagent_models: {haiku: fast}");
        var wt = mock(WorktreeManager.class);
        when(wt.create("team-qa/reader","HEAD",false)).thenReturn(new Worktree(
            "team-qa/reader",root,"branch","HEAD","abc",java.time.Instant.now(),false));
        var svc = new SubAgentServices(catalog,provider,cfg,root,cfg.options(),null,null,tasks,
            null,new ForegroundSubAgentTracker(),List::of,wt);
        var teams = new TeamManager(root, wt, tasks, null);
        var team = teams.create("qa", "");
        var finished = new LinkedBlockingQueue<BackgroundTask>();
        tasks.subscribeDone(finished::add);
        var first = new AgentTool(svc,teams).execute(Map.of("name","reader","teamName","qa",
            "description","first","prompt","initial request","subagent_type","explore","model","inherit"));
        assertThat(first.success()).as(first.toString()).isTrue();
        assertThat(finished.poll(10,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        checkExplore(body("parent","parent-key"),"parent");
        var member = team.findMember("reader").orElseThrow();
        new DefaultTeammateResumeHandler(teams,svc).resumeIfStopped(team,member,"follow up");
        assertThat(finished.poll(10,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.COMPLETED);
        var second = body("parent","parent-key");
        checkExplore(second,"parent");
        assertThat(second.path("messages").toString()).contains("initial request","follow up","OK");
    }

    @Test void teamFailureIsNeverAnnouncedToLeadAsCompletedWork() throws Exception {
        var cfg = config("");
        server.setDispatcher(new okhttp3.mockwebserver.Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                return new MockResponse().setResponseCode(400).setBody("bad request");
            }
        });
        var wt = mock(WorktreeManager.class);
        when(wt.create("team-qa/reader","HEAD",false)).thenReturn(new Worktree(
            "team-qa/reader",root,"branch","HEAD","abc",java.time.Instant.now(),false));
        var svc = new SubAgentServices(catalog,provider,cfg,root,cfg.options(),null,null,tasks,
            null,new ForegroundSubAgentTracker(),List::of,wt);
        var teams = new TeamManager(root, wt, tasks, null);
        var team = teams.create("qa", "");
        var finished = new CompletableFuture<BackgroundTask>();
        tasks.subscribeDone(finished::complete);
        var first = new AgentTool(svc,teams).execute(Map.of("name","reader","teamName","qa",
            "description","first","prompt","initial request","subagent_type","plan"));
        assertThat(first.success()).as(first.toString()).isTrue();
        assertThat(finished.get(10,TimeUnit.SECONDS).status()).isEqualTo(TaskStatus.FAILED);
        var mail = new Mailbox(team.configDir()).claimUnread("lead");
        assertThat(mail).hasSize(1);
        assertThat(mail.getFirst().content()).contains("FAILED").doesNotContain("finished work");
    }
}

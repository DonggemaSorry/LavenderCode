package com.lavendercode.chat.terminal;

import com.lavendercode.core.command.CommandContext;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.team.*;
import com.lavendercode.core.tool.TeamDeleteTool;
import com.lavendercode.core.worktree.*;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class TeamDeletionSafetyTest {
    @TempDir Path home;
    private final ProcessGitCli git = new ProcessGitCli();
    private final AtomicBoolean failRemoval = new AtomicBoolean();
    private final TaskManager tasks = new TaskManager();
    private WorktreeManager trees;
    private TeamManager teams;
    private Team team;
    private Path repo;
    private String previous;

    @BeforeEach void setup() throws Exception {
        previous = System.setProperty("LAVENDERCODE_TEAM_BACKEND", "in-process");
        repo = Files.createDirectory(home.resolve("project"));
        initRepository(repo);
        trees = new WorktreeManager(repo, (cwd, args) -> {
            if (failRemoval.get() && args.getFirst().equals("worktree") && args.get(1).equals("remove")) {
                throw new GitCli.GitCliException("simulated lock");
            }
            return git.run(cwd, args);
        });
        teams = new TeamManager(home, trees, tasks, null);
        team = teams.create("demo", "");
    }

    private void initRepository(Path repo) throws Exception {
        git.run(repo, List.of("init"));
        git.run(repo, List.of("config", "user.name", "test"));
        git.run(repo, List.of("config", "user.email", "test@example.org"));
        Files.writeString(repo.resolve("code.txt"), "base\n");
        Files.writeString(repo.resolve(".gitignore"), ".lavendercode/\n*.ignored\n");
        git.run(repo, List.of("add", "code.txt", ".gitignore"));
        git.run(repo, List.of("commit", "-m", "fixture"));
    }

    @AfterEach void restore() {
        if (previous == null) System.clearProperty("LAVENDERCODE_TEAM_BACKEND");
        else System.setProperty("LAVENDERCODE_TEAM_BACKEND", previous);
    }

    private Worktree member(String name, String id, boolean active) {
        Worktree wt = trees.create("team-demo/" + name, "HEAD", false);
        team.addMember(new TeammateInfo(name, id, "", "", wt.path(), wt.branch(),
            BackendType.IN_PROCESS, "", active, false, null));
        return wt;
    }

    @ParameterizedTest
    @ValueSource(strings = {"untracked", "modified", "staged", "ignored", "unmerged"})
    void deleteToolPreservesMemberWorkEvenAfterRestart(String kind) throws Exception {
        Worktree wt = member("dev", "inactive", false);
        String file = switch (kind) {
            case "ignored" -> "notes.ignored";
            case "untracked" -> "new.txt";
            default -> "code.txt";
        };
        Path changed = wt.path().resolve(file);
        Files.writeString(changed, "keep\n");
        if (kind.equals("staged") || kind.equals("unmerged")) git.run(wt.path(), List.of("add", file));
        if (kind.equals("unmerged")) git.run(wt.path(), List.of("commit", "-m", "not merged"));
        String tip = git.run(wt.path(), List.of("rev-parse", "HEAD"));
        var restarted = new TeamManager(home, new WorktreeManager(repo), tasks, null);
        var tool = new TeamDeleteTool(restarted);
        for (boolean force : List.of(false, true)) {
            var result = tool.execute(Map.of("teamName", "demo", "force", force));
            assertThat(result.success()).isFalse();
            assertThat(result.summary()).contains(wt.branch(), wt.path().toString());
            assertThat(changed).hasContent("keep\n");
            assertThat(git.run(repo, List.of("rev-parse", wt.branch()))).isEqualTo(tip);
            assertThat(team.configPath()).exists();
        }
    }

    @Test void cliPreflightsAllMembersBeforeCleaningAny() throws Exception {
        var clean = member("clean", "a", false);
        var dirty = member("dirty", "b", false);
        Files.writeString(dirty.path().resolve("new.txt"), "work");
        var ctx = mock(CommandContext.class);
        when(ctx.teamManager()).thenReturn(teams);
        BuiltinCommandRegistrar.handleTeam(ctx, "delete demo --force");
        verify(ctx).printMessage(contains(dirty.branch()));
        assertThat(clean.path()).isDirectory();
        assertThat(dirty.path()).isDirectory();
        assertThat(teams.get("demo")).isPresent();
    }

    @Test void gitRefusalDoesNotFallBackToRecursiveRemoval() {
        var wt = member("dev", "id", false);
        failRemoval.set(true);
        assertThatThrownBy(() -> teams.delete("demo", false)).hasMessageContaining("simulated lock");
        assertThat(wt.path().resolve("code.txt")).exists();
        assertThat(team.configPath()).exists();
        failRemoval.set(false);
        teams.delete("demo", false);
        assertThat(wt.path()).doesNotExist();
        assertThat(team.configPath()).doesNotExist();
    }

    @Test void forceRequestsStopButCannotRemoveWhileWorkerIsRunning() throws Exception {
        var release = new CountDownLatch(1);
        String id = tasks.launch(() -> { release.await(30, TimeUnit.SECONDS); return "done"; },
            "busy", null, null, null, new com.lavendercode.core.task.BackgroundTask.Origin("general-purpose", "demo"));
        try {
            var wt = member("busy", id, true);
            assertThatThrownBy(() -> teams.delete("demo", true)).hasMessageContaining("busy");
            assertThat(tasks.get(id).cancelFlag().get()).isTrue();
            assertThat(team.configPath()).exists();
            assertThat(wt.path()).exists();
        } finally {
            release.countDown();
        }
    }

    @Test void cleanMergedWorkCanBeRemovedWithoutForce() throws Exception {
        var wt = member("dev", "id", false);
        Files.writeString(wt.path().resolve("code.txt"), "merged\n");
        git.run(wt.path(), List.of("commit", "-am", "work"));
        git.run(repo, List.of("merge", "--ff-only", wt.branch()));
        teams.delete("demo", false);
        assertThat(wt.path()).doesNotExist();
        assertThat(git.run(repo, List.of("branch", "--list", wt.branch()))).isEmpty();
        assertThat(repo.resolve("code.txt")).hasContent("merged\n");
        assertThat(teams.get("demo")).isEmpty();
    }

    @Test void mismatchedWorkspaceCannotBeDeletedFromAnotherProject() throws Exception {
        var original = member("dev", "id", false);
        Path other = Files.createDirectory(home.resolve("other"));
        initRepository(other);
        var second = new WorktreeManager(other);
        var unrelated = second.create(original.name(), "HEAD", false);
        var wrong = new TeamManager(home, second, tasks, null);
        assertThatThrownBy(() -> wrong.delete("demo", false)).hasMessageContaining("dev");
        assertThat(original.path()).exists();
        assertThat(unrelated.path()).exists();
        assertThat(team.configPath()).exists();
    }

    @Test void missingGitContextKeepsTheTeamRecord() {
        var wt = member("dev", "id", false);
        var noProject = new TeamManager(home, null, tasks, null);
        assertThatThrownBy(() -> noProject.delete("demo", true)).hasMessageContaining("dev");
        assertThat(wt.path()).exists();
        assertThat(team.configPath()).exists();
    }

    @Test void explicitWorktreeRemovalIsSeparateFromForceStop() throws Exception {
        var wt = member("dev", "id", false);
        Files.writeString(wt.path().resolve("new.txt"), "sample");
        assertThatThrownBy(() -> teams.delete("demo", true)).hasMessageContaining(wt.name());
        trees.remove(wt.name(), ExitOptions.discard());
        teams.delete("demo", false);
        assertThat(team.configPath()).doesNotExist();
    }

    @Test void currentInteractiveWorktreeIsNeverRemovedByTeamCleanup() {
        var wt = member("dev", "id", false);
        trees.enter(wt.name());
        assertThatThrownBy(() -> teams.delete("demo", true)).hasMessageContaining(wt.name());
        assertThat(trees.currentSession().worktreeName()).isEqualTo(wt.name());
        assertThat(wt.path()).exists();
    }

    @Test void creatingAReplacementMustNotResetAnExistingBranch() throws Exception {
        var wt = member("dev", "id", false);
        Files.writeString(wt.path().resolve("code.txt"), "committed work\n");
        git.run(wt.path(), List.of("commit", "-am", "work"));
        String tip = git.run(wt.path(), List.of("rev-parse", "HEAD"));
        git.run(repo, List.of("worktree", "remove", wt.path().toString()));
        var restarted = new WorktreeManager(repo);
        assertThatThrownBy(() -> restarted.create(wt.name(), "HEAD", false))
            .isInstanceOf(GitCli.GitCliException.class);
        assertThat(git.run(repo, List.of("rev-parse", wt.branch()))).isEqualTo(tip);
    }
}

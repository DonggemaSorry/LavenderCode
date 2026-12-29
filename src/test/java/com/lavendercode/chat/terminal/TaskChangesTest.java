package com.lavendercode.chat.terminal;

import com.lavendercode.core.permission.PermissionDecision;
import com.lavendercode.core.permission.PermissionOutcome;
import com.lavendercode.core.tool.ExecuteCommandTool;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ToolResult;
import com.lavendercode.core.tool.WriteFileTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class TaskChangesTest {
    @TempDir Path root;

    @Test
    void exportsAndUndoesOnlyAgentChangesAcrossBatchesAndReload() throws IOException, InterruptedException {
        Path repo = repository();
        Path journal = root.resolve("journal");
        Files.writeString(repo.resolve("shared file.txt"), "staged\n");
        git(repo, "add", "shared file.txt");
        Files.writeString(repo.resolve("shared file.txt"), "user working copy\r\n");
        Files.writeString(repo.resolve("unrelated.txt"), "before task\n");

        var changes = new TaskChanges(journal, repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt"), repo.resolve("deleted.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent first version\r\n");
        Files.delete(repo.resolve("deleted.txt"));
        changes.afterBatch();

        Files.writeString(repo.resolve("unrelated.txt"), "edited between batches\n");
        changes = new TaskChanges(journal, repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt"), repo.resolve("added.bin")));
        Files.writeString(repo.resolve("shared file.txt"), "agent final version\r\n");
        Files.write(repo.resolve("added.bin"), new byte[]{0, 3, -1});
        changes.afterBatch();

        byte[] patch = changes.patch();
        String diff = new String(patch, StandardCharsets.UTF_8);
        assertTrue(diff.contains("user working copy"));
        assertTrue(diff.contains("agent final version"));
        assertTrue(diff.contains("GIT binary patch"));
        assertFalse(diff.contains("unrelated.txt"));
        assertFalse(diff.contains("agent first version"));

        assertEquals(3, changes.undo());
        assertEquals("user working copy\r\n", Files.readString(repo.resolve("shared file.txt")));
        assertEquals("staged\n", git(repo, "show", ":shared file.txt"));
        assertEquals("deleted\n", Files.readString(repo.resolve("deleted.txt")));
        assertEquals("edited between batches\n", Files.readString(repo.resolve("unrelated.txt")));
        assertFalse(Files.exists(repo.resolve("added.bin")));
        assertEquals(0, new TaskChanges(journal, repo).undo());

        Path exported = Files.write(root.resolve("task.patch"), patch);
        git(repo, "apply", "-p2", exported.toString());
        assertArrayEquals(new byte[]{0, 3, -1}, Files.readAllBytes(repo.resolve("added.bin")));
        assertEquals("agent final version\r\n", Files.readString(repo.resolve("shared file.txt")));
    }

    @Test
    void refusesEntireUndoWhenAFileWasEditedAfterTheTask() throws IOException, InterruptedException {
        Path repo = repository();
        var changes = new TaskChanges(root.resolve("journal"), repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt"), repo.resolve("added.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent edit\n");
        Files.writeString(repo.resolve("added.txt"), "agent created\n");
        changes.afterBatch();
        Files.writeString(repo.resolve("shared file.txt"), "user edit after task\n");

        assertThrows(IOException.class, changes::undo);
        assertEquals("user edit after task\n", Files.readString(repo.resolve("shared file.txt")));
        assertEquals("agent created\n", Files.readString(repo.resolve("added.txt")));
    }

    @Test
    void refusesUndoIfUserEditedATouchedFileBetweenBatches() throws IOException, InterruptedException {
        Path repo = repository();
        Path journal = root.resolve("journal");
        var changes = new TaskChanges(journal, repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent first edit\n");
        changes.afterBatch();
        Files.writeString(repo.resolve("shared file.txt"), "user edit between batches\n");
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent second edit\n");
        changes.afterBatch();

        assertThrows(IOException.class, new TaskChanges(journal, repo)::undo);
        assertEquals("agent second edit\n", Files.readString(repo.resolve("shared file.txt")));
    }

    @Test
    void directFileToolsRecordOnlyTheirDeclaredTargets() throws IOException, InterruptedException {
        Path repo = repository();
        var changes = new TaskChanges(root.resolve("journal"), repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent edit\n");
        Files.writeString(repo.resolve("deleted.txt"), "unrelated user edit during file operation\n");
        changes.afterBatch();

        assertEquals(1, changes.undo());
        assertEquals("index original\n", Files.readString(repo.resolve("shared file.txt")));
        assertEquals("unrelated user edit during file operation\n", Files.readString(repo.resolve("deleted.txt")));
    }

    @Test
    void shellChangesCanBeExportedButCannotBeUndoneAutomatically() throws IOException, InterruptedException {
        Path repo = repository();
        var changes = new TaskChanges(root.resolve("journal"), repo);
        changes.beforeBatch();
        Files.writeString(repo.resolve("shared file.txt"), "unattributed change\n");
        changes.afterBatch();

        assertTrue(new String(changes.patch(), StandardCharsets.UTF_8).contains("+unattributed change"));
        assertThrows(IOException.class, changes::undo);
        assertEquals("unattributed change\n", Files.readString(repo.resolve("shared file.txt")));
    }

    @Test
    void rejectsUndoAfterTheBranchChanges() throws IOException, InterruptedException {
        Path repo = repository();
        var changes = new TaskChanges(root.resolve("journal"), repo);
        changes.beforeBatch(java.util.List.of(repo.resolve("shared file.txt")));
        Files.writeString(repo.resolve("shared file.txt"), "agent edit\n");
        changes.afterBatch();

        git(repo, "symbolic-ref", "HEAD", "refs/heads/other-branch");
        assertThrows(IOException.class, changes::undo);
        assertEquals("agent edit\n", Files.readString(repo.resolve("shared file.txt")));
    }

    @Test
    void deniesWriteWithoutRecordingTheUsersEditDuringApproval() throws IOException, InterruptedException {
        Path repo = repository();
        Path session = Files.createDirectory(root.resolve("session"));
        var write = new WriteFileTool();
        var previous = ToolRegistry.get(write.name());
        ToolRegistry.register(write);
        try {
            var progress = new TaskProgress(session, "update shared file", repo);
            progress.begin(false);
            var executor = new BatchingToolExecutor(10, 10, (context, cancelled) -> {
                assertDoesNotThrow(() -> Files.writeString(repo.resolve("shared file.txt"), "user edited\n"));
                return PermissionOutcome.deny(new PermissionDecision.Deny("test", "rejected", ""));
            }, repo);
            var calls = List.of(new ToolCall("write", write.name(), Map.of("path", "shared file.txt", "content", "agent")));
            progress.beforeBatch(calls);
            var result = executor.execute(calls, event -> {}, new AtomicBoolean(), progress);
            progress.afterBatch(calls, result);

            assertEquals("PERMISSION_DENIED", result.getFirst().errorCategory());
            var saved = TaskProgress.load(session);
            assertEquals(0, saved.changes().patch().length);
            assertEquals(0, saved.changes().undo());
            assertEquals("user edited\n", Files.readString(repo.resolve("shared file.txt")));
        } finally {
            if (previous == null) ToolRegistry.unregister(write.name());
            else ToolRegistry.register(previous);
        }
    }

    @Test
    void directWriteToAnIgnoredFileAlsoRequiresValidation() throws Exception {
        Path repo = repository();
        Files.writeString(repo.resolve(".gitignore"), "Local.java\n");
        Files.writeString(repo.resolve("Local.java"), "class Local {}");
        var write = new WriteFileTool();
        var previous = ToolRegistry.get(write.name());
        ToolRegistry.register(write);
        try {
            var progress = new TaskProgress(Files.createDirectory(root.resolve("session")), "fix", repo);
            progress.begin(false);
            var call = new ToolCall("write", write.name(), Map.of("path", "Local.java"));
            progress.beforeBatch(List.of(call));
            assertTrue(progress.beforeTool(call));
            Files.writeString(repo.resolve("Local.java"), "class Local { int x; }");
            var result = ToolResult.success("ok", "");
            progress.afterTool(result);
            progress.afterBatch(List.of(call), List.of(result));
            assertEquals(TaskEvidence.Acceptance.REQUIRED, progress.finishIfVerified(null));
            assertTrue(progress.report().contains("Local.java"));
            assertEquals(0, progress.changes().patch().length);
        } finally {
            if (previous == null) ToolRegistry.unregister(write.name());
            else ToolRegistry.register(previous);
        }
    }

    @Test
    void verificationReusesGitJournalAndRechecksTheWorkingTreeBeforeClosing() throws Exception {
        Path repo = repository();
        Path session = Files.createDirectory(root.resolve("session"));
        Files.writeString(repo.resolve("pom.xml"), "<project/>");
        Files.writeString(repo.resolve(".gitignore"), "target/\n");
        var tool = new ExecuteCommandTool(true, 60, 5000);
        var previous = ToolRegistry.get(tool.name());
        ToolRegistry.register(tool);
        try {
            var progress = new TaskProgress(session, "fix", repo);
            progress.begin(false);
            var call = new ToolCall("verify", tool.name(), Map.of("command", "mvn test"));
            progress.beforeBatch(List.of(call));
            assertTrue(progress.beforeTool(call));
            var reports = Files.createDirectories(repo.resolve("target/surefire-reports"));
            Files.writeString(reports.resolve("TEST-Example.xml"), "<testsuite tests='1'/>");
            var result = ToolResult.success("ok", "");
            progress.afterTool(result);
            progress.afterBatch(List.of(call), List.of(result));
            assertEquals(TaskEvidence.Acceptance.VERIFIED, progress.acceptance("mvn test"));
            Files.writeString(repo.resolve("shared file.txt"), "user changed this");
            assertEquals(TaskEvidence.Acceptance.REQUIRED, progress.finishIfVerified("mvn test"));
            assertFalse(TaskProgress.load(session).finished());
            assertEquals(0, progress.changes().patch().length);
        } finally {
            if (previous == null) ToolRegistry.unregister(tool.name());
            else ToolRegistry.register(previous);
        }
    }

    @Test
    void restoresExactBytesWhenRepositoryDeclaresCrLf() throws IOException, InterruptedException {
        Path repo = repository();
        git(repo, "config", "core.autocrlf", "true");
        Files.writeString(repo.resolve(".gitattributes"), "*.txt text eol=crlf\n");
        Path shared = repo.resolve("shared file.txt");
        Files.writeString(shared, "user work\r\n");
        var changes = new TaskChanges(root.resolve("journal"), repo);
        changes.beforeBatch(List.of(shared));
        Files.writeString(shared, "agent edit\n");
        changes.afterBatch();

        assertEquals(1, changes.undo());
        assertArrayEquals("user work\r\n".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(shared));
    }

    private Path repository() throws IOException, InterruptedException {
        Path repo = Files.createDirectory(root.resolve("repo"));
        git(repo, "init", "--quiet");
        git(repo, "config", "core.autocrlf", "false");
        Files.writeString(repo.resolve("shared file.txt"), "index original\n");
        Files.writeString(repo.resolve("deleted.txt"), "deleted\n");
        git(repo, "add", "--all");
        return repo;
    }

    private static String git(Path repo, String... args) throws IOException, InterruptedException {
        var command = new java.util.ArrayList<String>();
        command.add("git");
        command.addAll(java.util.List.of(args));
        Process process = new ProcessBuilder(command).directory(repo.toFile()).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), output);
        return output;
    }
}

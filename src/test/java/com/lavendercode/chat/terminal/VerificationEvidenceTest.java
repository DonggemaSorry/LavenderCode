package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ExecuteCommandTool;
import com.lavendercode.core.tool.ReadFileTool;
import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolContext;
import com.lavendercode.core.tool.ToolRegistry;
import com.lavendercode.core.tool.ToolResult;
import com.lavendercode.core.tool.WriteFileTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.lavendercode.chat.terminal.TaskEvidence.Acceptance.*;
import static org.assertj.core.api.Assertions.assertThat;

class VerificationEvidenceTest {
    private static final String PASS = "Tests run: 2, Failures: 0, Errors: 0, Skipped: 0";
    private static final String GREEN = "<testsuite tests='3' failures='0' errors='0' skipped='1'/>";
    @TempDir Path root;
    private TaskProgress progress;
    private Path file;
    private ToolCall command(String text) {
        return new ToolCall(UUID.randomUUID().toString(), "execute_command", Map.of("command", text));
    }

    @BeforeEach
    void setUp() throws Exception {
        ToolRegistry.clear();
        ToolRegistry.register(new WriteFileTool());
        ToolRegistry.register(new ExecuteCommandTool(true, 60, 5000));
        Files.writeString(root.resolve("pom.xml"), "<project/>");
        file = Files.writeString(root.resolve("Fix.java"), "class Fix {}");
        progress = new TaskProgress(null, "fix the project", root);
        progress.begin(false);
    }

    @AfterEach void cleanUp() { ToolRegistry.clear(); }

    @FunctionalInterface interface Effect { void run() throws Exception; }

    private void observe(ToolCall call, String output, Effect effect) throws Exception {
        var result = ToolResult.success("exit 0", output);
        progress.beforeBatch(List.of(call));
        boolean tracked = progress.beforeTool(call);
        effect.run();
        if (tracked) progress.afterTool(result);
        progress.afterBatch(List.of(call), List.of(result));
    }

    private void write(String relative) throws Exception {
        var target = root.resolve(relative);
        Files.createDirectories(target.getParent());
        observe(new ToolCall("edit", "write_file", Map.of("path", relative)), "written",
            () -> Files.writeString(target, "class Fix { int a; }"));
    }

    private static void report(Path module, String xml) throws IOException {
        Path dir = Files.createDirectories(module.resolve("target/surefire-reports"));
        Files.writeString(dir.resolve("TEST-FixTest.xml"), xml);
    }

    @ParameterizedTest
    @ValueSource(strings={"BUILD SUCCESS", "No tests to run.", "Tests run: 0, Failures: 0, Errors: 0, Skipped: 0",
        "Tests run: 3, Failures: 0, Errors: 0, Skipped: 3", ""})
    void exitZeroWithoutExecutedTestsKeepsTheTaskOpen(String log) throws Exception {
        write("Fix.java");
        observe(command("mvn test"), log, () -> {});
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
        assertThat(progress.report()).contains("待确认");
    }

    @ParameterizedTest
    @ValueSource(strings={"<testsuite tests='0' failures='0' errors='0' skipped='0'/>",
        "<testsuite tests='2' failures='0' errors='0' skipped='2'/>", "<broken>",
        "<testsuite tests='-2'/>", "<testsuite tests='1' skipped='2'/>",
        "<!DOCTYPE testsuite [<!ENTITY x '1'>]><testsuite tests='&x;'/>"})
    void invalidEmptyOrAllSkippedReportsDoNotCount(String xml) throws Exception {
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> report(root, xml));
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }

    @Test
    void staleReportCannotBeReusedEvenWithAPositiveLog() throws Exception {
        report(root, GREEN);
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> {});
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }

    @Test
    void recordsInputAndReportIdsWithoutSerializingSourceOrTestOutput() throws Exception {
        var saved = Files.createDirectory(root.resolve(".lavendercode"));
        progress = new TaskProgress(saved, "repair", root);
        progress.begin(false);
        write("Fix.java");
        observe(command("mvn test"), "private test output", () -> report(root, GREEN));
        String first = Files.readString(saved.resolve("task-progress.json"));
        assertThat(first).containsPattern("\"inputId\":\"[a-f0-9]{64}\"")
            .containsPattern("\"reportId\":\"[a-f0-9]{64}\"")
            .doesNotContain("class Fix", "private test output", "<testsuite");
        var checks = new com.fasterxml.jackson.databind.ObjectMapper().readTree(first).at("/evidence/checks");
        Files.writeString(file, "class Fix { int changed; }");
        observe(command("mvn test"), PASS, () -> report(root, GREEN.replace("3", "11")));
        var changed = new com.fasterxml.jackson.databind.ObjectMapper().readTree(
            saved.resolve("task-progress.json").toFile()).at("/evidence/checks/1");
        assertThat(changed.path("inputId")).isNotEqualTo(checks.get(0).path("inputId"));
        assertThat(changed.path("reportId")).isNotEqualTo(checks.get(0).path("reportId"));
        assertThat(TaskProgress.load(saved).report()).contains("执行 10 项");
    }

    private void read(String relative, int limit) {
        var call = new ToolCall("read", "read_file", Map.of("path", relative, "limit", limit));
        var result = new ReadFileTool().execute(ToolContext.empty().withCwd(root), call.parameters());
        progress.beforeBatch(List.of(call));
        progress.afterBatch(List.of(call), List.of(result));
    }

    @Test
    void docsOnlyCanBeReadBackInsteadOfRunningCodeButCannotSkipAnExplicitPolicy() throws Exception {
        observe(new ToolCall("doc", "write_file", Map.of("path", "README.md")), "written",
            () -> Files.writeString(root.resolve("README.md"), "# Title\nBody\n"));
        read("README.md", 1);
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
        read("README.md", 10);
        assertThat(progress.acceptance("mvn test")).isEqualTo(REQUIRED);
        assertThat(progress.finishIfVerified(null)).isEqualTo(VERIFIED);
        assertThat(progress.report()).contains("文档已完整回读").doesNotContain("尚未验证");
    }

    @Test
    void readingDocsCannotValidateChangedSourcesOrLaterEdits() throws Exception {
        write("docs/spec.md");
        read("docs/spec.md", 10);
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
        Files.writeString(root.resolve("docs/spec.md"), "changed again");
        assertThat(progress.finishIfVerified(null)).isEqualTo(REQUIRED);
        read("docs/spec.md", 10);
        write("Fix.java");
        read("Fix.java", 10);
        read("docs/spec.md", 10);
        assertThat(progress.finishIfVerified(null)).isEqualTo(REQUIRED);
    }

    @Test
    void freshReportWorksEvenWhenQuietAndShowsExecutedCount() throws Exception {
        write("Fix.java");
        observe(command("mvn -q test"), "", () -> report(root, GREEN));
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
        assertThat(progress.report()).contains("执行 2");
    }

    @Test
    void explicitFailureInFreshReportOverridesExitZero() throws Exception {
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> report(root,
            "<testsuite tests='1' failures='1' errors='0' skipped='0'/>"));
        assertThat(progress.acceptance(null)).isEqualTo(FAILED);
    }

    @Test
    void passingAnUnrelatedModuleDoesNotVerifyTheEditedModule() throws Exception {
        for (String module : List.of("a", "b")) {
            Files.writeString(Files.createDirectory(root.resolve(module)).resolve("pom.xml"), "<project/>");
        }
        write("a/src/main/java/Fix.java");
        observe(command("mvn test"), PASS, () -> report(root.resolve("b"), GREEN));
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
        observe(command("mvn test"), PASS, () -> report(root.resolve("a"), GREEN));
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
    }

    @Test
    void subdirectoryCheckDoesNotVerifyAParentEdit() throws Exception {
        write("Fix.java");
        var call = new ToolCall("verify", "execute_command", Map.of("command", "mvn test", "working_dir", "sub"));
        Files.writeString(Files.createDirectory(root.resolve("sub")).resolve("pom.xml"), "<project/>");
        observe(call, PASS, () -> report(root.resolve("sub"), GREEN));
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }

    @Test
    void changesDuringTheRunInvalidateItsVerdict() throws Exception {
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> {
            report(root, GREEN);
            Files.writeString(file, "class Fix { int b; }");
        });
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
        assertThat(progress.report()).contains("验证期间");
    }

    @Test
    void laterExternalEditMakesEvenASuccessfulReportStale() throws Exception {
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> report(root, GREEN));
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
        Files.writeString(file, "class Fix { int b; }");
        progress.complete();
        assertThat(progress.finished()).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings={"new", "changed", "deleted", "renamed"})
    void commandChangesAlsoRequireTestsWithoutAnyPriorEdit(String kind) throws Exception {
        observe(command("format"), "OK", () -> {
            switch (kind) {
                case "new" -> Files.writeString(root.resolve("Another.java"), "class Another {}");
                case "changed" -> Files.writeString(file, "class Fix { int x; }");
                case "deleted" -> Files.delete(file);
                case "renamed" -> Files.move(file, root.resolve("Other.java"));
            }
        });
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }

    @Test
    void externalChangeBetweenSuccessfulCommandsInvalidatesTheRequiredOne() throws Exception {
        write("Fix.java");
        observe(command("mvn verify"), PASS, () -> report(root, GREEN));
        Files.writeString(file, "class Fix { int b; }");
        observe(command("mvn test"), PASS, () -> report(root, GREEN.replace("3", "12")));
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
        assertThat(progress.finishIfVerified("mvn verify")).isEqualTo(REQUIRED);
        assertThat(progress.finished()).isFalse();
    }

    @Test
    void lateWriteAfterBackgroundLaunchIsSeenAtFinalAcceptance() throws Exception {
        observe(command("launch-worker"), "started", () -> {});
        assertThat(progress.acceptance(null)).isEqualTo(NOT_REQUIRED);
        Files.writeString(file, "class Fix { int late; }");
        assertThat(progress.finishIfVerified(null)).isEqualTo(REQUIRED);
        assertThat(progress.report()).contains("Fix.java");
        assertThat(progress.finished()).isFalse();
    }

    @Test
    void buildIsAValidPackageInsideSourceTrees() throws Exception {
        var dir = Files.createDirectories(root.resolve("mod/src/main/java/example/build"));
        observe(command("format"), "OK", () -> Files.writeString(dir.resolve("Build.java"), "class Build {}"));
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }

    @Test
    void unchangedInputsAndBuildOutputDoNotInvalidateAGreenRun() throws Exception {
        write("Fix.java");
        observe(command("mvn test"), PASS, () -> report(root, GREEN));
        observe(command("format"), "OK", () -> {
            Files.writeString(file, Files.readString(file));
            Files.writeString(root.resolve("target/out.class"), "output");
        });
        assertThat(progress.acceptance(null)).isEqualTo(VERIFIED);
    }

    @Test
    void changesAfterValidationInTheSameBatchWinOverTheEarlierReport() throws Exception {
        var calls = List.of(command("mvn test"), command("format"));
        var pass = ToolResult.success("ok", PASS);
        var ok = ToolResult.success("ok", "");
        progress.beforeBatch(calls);
        boolean capture = progress.beforeTool(calls.get(0));
        report(root, GREEN);
        if (capture) progress.afterTool(pass);
        capture = progress.beforeTool(calls.get(1));
        Files.writeString(file, "class Fix { int changed; }");
        if (capture) progress.afterTool(ok);
        progress.afterBatch(calls, List.of(pass, ok));
        assertThat(progress.acceptance(null)).isEqualTo(REQUIRED);
    }
}

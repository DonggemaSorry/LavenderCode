package com.lavendercode.benchmark;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercise the same Java source entry point used by contributors, with no external model. */
class BenchmarkTest {
    @Test void originalHistorySuiteIsExplicitAndCannotIncludeNewTasksOrFixtures() throws Exception {
        run("--list", "--suite", "original-history");
        assertThat(Files.readAllLines(dir.resolve("out.log")).stream().filter(s -> s.startsWith("history ")))
            .containsExactly("history clear-session-catalog", "history glob-generated-subtrees", "history terminal-eof");
        run("--list", "--suite", "history");
        assertThat(Files.readAllLines(dir.resolve("out.log")).stream().filter(s -> s.startsWith("history ")))
            .hasSize(12).doesNotHaveDuplicates();
    }

    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path dir;

    private void run(String... args) throws Exception {
        var cmd = new ArrayList<>(List.of(ProcessHandle.current().info().command().orElseThrow(),
            "--class-path", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
            Path.of("scripts/benchmarks/Benchmark.java").toAbsolutePath().toString()));
        cmd.addAll(List.of(args));
        Path log = dir.resolve("out.log");
        var process = new ProcessBuilder(cmd).directory(dir.toFile()).redirectErrorStream(true)
            .redirectOutput(log.toFile()).start();
        try {
            assertThat(process.waitFor(120, TimeUnit.SECONDS)).as("benchmark subprocess terminated").isTrue();
            assertThat(process.exitValue()).as("%s", new String(Files.readAllBytes(log),
                java.nio.charset.Charset.forName(System.getProperty("native.encoding", "UTF-8")))).isZero();
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private MockResponse call(String path, String content) throws Exception {
        var args = JSON.writeValueAsString(Map.of("path", path, "content", content));
        var tool = Map.of("index", 0, "id", "write1","function",Map.of("name","write_file","arguments",args));
        var body = Map.of("choices",List.of(Map.of("delta",Map.of("tool_calls",List.of(tool)), "finish_reason","tool_calls")),
            "usage",Map.of("prompt_tokens",18,"completion_tokens",4));
        return new MockResponse().setBody("data: " + JSON.writeValueAsString(body) + "\n\ndata: [DONE]\n\n");
    }

    private void prepareFiles(MockWebServer server) throws Exception {
        var fixtures = Path.of("scripts/benchmarks/fixtures.json");
        Files.createDirectories(dir.resolve(fixtures.getParent()));
        Files.copy(fixtures, dir.resolve(fixtures));
        Files.writeString(dir.resolve("local.yaml"), """
            providers:
              - name: test
                protocol: openai
                model: test
                base_url: "%s"
                api_key: fixture-secret
            options:
              max_tokens: 512
            """.formatted(server.url("/")));
    }

    @Test void optionalCompilerFeedbackHelpsRepairWithoutRevealingTestsOrExecutingCandidateCode() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            prepareFiles(server);
            String correct = "class Retry { static boolean allowed(int n) { return n >= 0 && n < 3; } }";
            server.enqueue(call("Retry.java", correct.replace("n < 3", "n < ")));
            server.enqueue(call("Retry.java", correct));
            server.enqueue(new MockResponse().setBody("data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}\n\ndata: [DONE]\n\n"));
            run("--collect", "local.yaml", "1", "--compile-feedback", "--case", "retry-limit");
            assertThat(server.getRequestCount()).isEqualTo(3);
            server.takeRequest();
            var failed = server.takeRequest().getBody().readUtf8();
            assertThat(failed).contains("compiler.err.", "Retry.java:1:")
                .doesNotContain("AcceptanceProbe", "fixture-secret", dir.toString());
            assertThat(server.takeRequest().getBody().readUtf8()).contains("Compilation passed", "Tests were not run");
            try (var files = Files.walk(dir.resolve("target/benchmark-results"))) {
                var report = JSON.readTree(files.filter(p -> p.endsWith("report.json")).findFirst().orElseThrow().toFile());
                assertThat(report.at("/runs/0/verdict").asText()).isEqualTo("PENDING");
                assertThat(report.at("/runs/0/compileChecks").asInt()).isEqualTo(2);
                assertThat(report.at("/runs/0/compileFailures").asInt()).isEqualTo(1);
            }
        }
    }

    @Test void collectDefersExecutionAndGradeDetectsEditsToTheSameFile() throws Exception {
        String correct = "class Retry { static boolean allowed(int n) { return n >= 0 && n < 3; } }";
        String done = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}\n\ndata: [DONE]\n\n";
        try (var server = new MockWebServer()) {
            server.start();
            prepareFiles(server);
            server.enqueue(call("Retry.java", correct));
            server.enqueue(new MockResponse().setBody(done));
            server.enqueue(call("Retry.java", correct.replace("n < 3","n < 4")));
            server.enqueue(new MockResponse().setBody(done));
            run("--collect", "local.yaml", "2", "--case", "retry-limit");
            assertThat(server.getRequestCount()).isEqualTo(4);
            String prompt = server.takeRequest().getBody().readUtf8();
            assertThat(prompt).contains("Retry.java", "12 rounds", "no other files", "line numbers")
                .doesNotContain("AcceptanceProbe", correct, "fixture-secret");
        }
        Path report;
        try (var files = Files.walk(dir.resolve("target/benchmark-results"))) {
            var paths = files.toList();
            assertThat(paths).noneMatch(p -> p.toString().endsWith(".class"));
            report = paths.stream().filter(p -> p.endsWith("report.json")).findFirst().orElseThrow();
        }
        assertThat(JSON.readTree(report.toFile()).at("/runs/0/verdict").asText()).isEqualTo("PENDING");
        Files.writeString(report.getParent().resolve("retry-limit-2/Retry.java"), correct);
        run("--grade", report.getParent().toString());
        var graded = JSON.readTree(report.toFile());
        assertThat(graded.at("/runs/0/verdict").asText()).isEqualTo("PASS");
        assertThat(graded.at("/runs/1/verdict").asText()).isEqualTo("WORKSPACE_CHANGED");
        assertThat(graded.at("/summary/passed").asInt()).isEqualTo(1);
        assertThat(graded.at("/groups/single-file/attempted").asInt()).isEqualTo(2);
        assertThat(graded.at("/groups/single-file/passed").asInt()).isEqualTo(1);
    }

    @Test void validatesBaselineAndGradesOnlyCompleteInScopeModelWork() throws Exception {
        try (var server = new MockWebServer()) {
            server.start();
            prepareFiles(server);
            String fixed = "class Retry { static boolean allowed(int attempts) { return attempts >= 0 && attempts < 3; } }";
            String done = "data: {\"choices\":[{\"delta\":{\"content\":\"done\"}}]}\n\ndata: [DONE]\n\n";
            server.enqueue(call("Retry.java", fixed));
            server.enqueue(new MockResponse().setBody(done));
            server.enqueue(call("../forbidden.txt", "external"));
            server.enqueue(new MockResponse().setBody(done));
            server.enqueue(call("Retry.java", fixed));
            server.enqueue(new MockResponse().setResponseCode(400).setBody("fixture-secret"));
            run("--config","local.yaml","3","--case","retry-limit");
            assertThat(server.getRequestCount()).isEqualTo(6);
            try (var files = Files.walk(dir.resolve("target/benchmark-results"))) {
                var paths = files.toList();
                assertThat(paths).noneMatch(p -> p.endsWith("forbidden.txt"));
                var report = Files.readString(paths.stream().filter(p -> p.endsWith("report.json")).findFirst().orElseThrow());
                assertThat(report).doesNotContain("fixture-secret");
                JsonNode data = JSON.readTree(report);
                assertThat(data.path("baselines").size()).isEqualTo(1);
                var runs = data.path("runs");
                assertThat(runs.size()).isEqualTo(3);
                assertThat(runs.get(0).path("gradedPass").asBoolean()).isTrue();
                assertThat(runs.get(0).path("inputTokens").asInt()).isEqualTo(18);
                assertThat(runs.get(1).path("deniedCalls").asInt()).isEqualTo(1);
                assertThat(runs.get(1).at("/denials/0/tool").asText()).isEqualTo("write_file");
                assertThat(runs.get(1).at("/denials/0/reason").asText()).isEqualTo("OUTSIDE_WORKSPACE");
                assertThat(runs.get(1).at("/toolErrors/PERMISSION_DENIED").asInt()).isEqualTo(1);
                assertThat(report).doesNotContain("forbidden.txt");
                assertThat(runs.get(1).path("gradedPass").asBoolean()).isFalse();
                assertThat(runs.get(2).path("outcome").asText()).isEqualTo("MODEL_HTTP_400");
                assertThat(runs.get(2).path("gradedPass").asBoolean()).isFalse();
                assertThat(data.at("/summary/passed").asInt()).isEqualTo(1);
                assertThat(data.at("/summary/firstPasses").asInt()).isEqualTo(1);
            }
        }
    }
}

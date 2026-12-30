package com.lavendercode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class StartupTrustTest {
    @TempDir Path root;

    @Test
    void rejectsImplicitProjectProviderBeforeParsingWithoutTerminal() throws Exception {
        Files.writeString(root.resolve("config.yaml"), "providers: []\n");
        var result = launch();
        assertThat(result.code()).isEqualTo(2);
        assertThat(result.output()).contains("--trust-project", "config.yaml");
        assertThat(result.output()).doesNotContain("Failed to load configuration");
        assertThat(root.resolve(".lavendercode/sessions")).doesNotExist();
    }

    @Test
    void explicitProviderDoesNotAuthorizePluginsRulesOrRoles() throws Exception {
        var specified = Files.writeString(root.resolve("provider.yaml"), "providers: []\n");
        Files.writeString(root.resolve(".LavenderCode.yaml"), "mcp_servers:\n  local:\n    command: do-not-log-command\n");
        Path config = Files.createDirectory(root.resolve(".lavendercode"));
        Files.writeString(config.resolve("hooks.yaml"), "do-not-log-hook");
        Files.writeString(config.resolve("permissions.yaml"), "do-not-log-rule");
        Files.createDirectories(config.resolve("agents"));
        Files.writeString(config.resolve("agents/reviewer.md"), "do-not-log-role");
        var denied = launch("--config", specified.toString());
        assertThat(denied.code()).isEqualTo(2);
        assertThat(denied.output()).contains(".LavenderCode.yaml", "hooks.yaml", "permissions.yaml", "agents")
                .doesNotContain("do-not-log");
        var trusted = launch("--trust-project", "--config", specified.toString());
        assertThat(trusted.code()).isEqualTo(1);
        assertThat(trusted.output()).contains("Failed to load configuration");
        assertThat(launch("--config", specified.toString()).code()).isEqualTo(2);
    }

    @Test
    void explicitConfigAloneStillReachesNormalConfigValidation() throws Exception {
        Files.writeString(root.resolve("config.yaml"), "providers: []\n");
        var result = launch("--config", "config.yaml");
        assertThat(result.code()).isEqualTo(1);
        assertThat(result.output()).contains("Failed to load configuration");
    }

    @Test void missingConfigArgumentCannotFallBackToProjectConfiguration() throws Exception {
        Files.writeString(root.resolve("config.yaml"), "providers: []\n");
        var result = launch("--trust-project", "--config");
        assertThat(result.code()).isEqualTo(2);
        assertThat(result.output()).contains("--config").doesNotContain("Failed to load configuration");
    }

    private record Result(int code, String output) {}

    private Result launch(String... args) throws Exception {
        String exe = System.getProperty("os.name").startsWith("Windows") ? "java.exe" : "java";
        var argv = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", exe).toString(),
                "-Duser.home=" + root.resolve("home"), "-Dstderr.encoding=UTF-8", "-cp",
                System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                LavenderCode.class.getName()));
        argv.addAll(List.of(args));
        var p = new ProcessBuilder(argv).directory(root.toFile()).redirectErrorStream(true).start();
        try {
            p.getOutputStream().close();
            assertThat(p.waitFor(20, TimeUnit.SECONDS)).isTrue();
            return new Result(p.exitValue(), new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }
}

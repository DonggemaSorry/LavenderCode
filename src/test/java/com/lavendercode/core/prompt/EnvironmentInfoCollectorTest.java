package com.lavendercode.core.prompt;

import com.lavendercode.core.worktree.ProcessGitCli;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.assertj.core.api.Assertions.assertThat;

class EnvironmentInfoCollectorTest {
    @Test
    void containsWorkingDirectory() {
        String result = EnvironmentInfoCollector.collect("test-model", "1.0.0");
        assertThat(result).contains("Working directory:");
        assertThat(result).contains(System.getProperty("user.dir").replace("\\", "/"));
    }

    @Test
    void containsPlatform() {
        String result = EnvironmentInfoCollector.collect("test-model", "1.0.0");
        assertThat(result).contains("Platform:");
        assertThat(result).contains(System.getProperty("os.name"));
    }

    @Test
    void containsDate() {
        String result = EnvironmentInfoCollector.collect("test-model", "1.0.0");
        assertThat(result).contains("Date:");
        assertThat(result).contains(java.time.LocalDate.now().toString());
    }

    @Test
    void containsModelAndVersion() {
        String result = EnvironmentInfoCollector.collect("claude-sonnet-4", "2.1.0");
        assertThat(result).contains("claude-sonnet-4");
        assertThat(result).contains("2.1.0");
    }

    @Test
    void includesGitStatusInGitRepo(@TempDir Path repo) throws Exception {
        var git = new ProcessGitCli();
        git.run(repo, List.of("init"));
        Files.writeString(repo.resolve("fixture.txt"), "local");
        git.run(repo, List.of("add", "-f", "fixture.txt"));
        String result = EnvironmentInfoCollector.collect("m", "v", repo.toString());
        assertThat(result).contains("Git status:", "fixture.txt");
    }

    @Test
    void doesNotContainApiKey(@TempDir Path tempDir) {
        String result = EnvironmentInfoCollector.collect("m", "v", tempDir.toString());
        assertThat(result).doesNotContain("api_key");
        assertThat(result).doesNotContain("apiKey");
        assertThat(result).doesNotContain("sk-");
    }

    @Test
    void omitsGitStatusInNonGitDir(@TempDir Path tempDir) {
        String result = EnvironmentInfoCollector.collect("m", "v", tempDir.toString());
        assertThat(result).contains("Working directory: " + tempDir.toString().replace("\\", "/"));
        assertThat(result).contains("Platform:");
        assertThat(result).doesNotContain("Git status:");
    }
}

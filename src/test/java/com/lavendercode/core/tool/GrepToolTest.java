package com.lavendercode.core.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class GrepToolTest {
    @TempDir
    Path dir;

    GrepTool tool = new GrepTool(200);

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void doesNotReadFilesThroughDiscoveredSymlinks() throws Exception {
        Path root = Files.createDirectory(dir.resolve("project"));
        Files.writeString(root.resolve("local.txt"), "needle local");
        Path outside = Files.writeString(dir.resolve("outside.txt"), "needle outside");
        Files.createSymbolicLink(root.resolve("link.txt"), outside);

        var result = tool.execute(Map.of("pattern", "needle", "directory", root.toString()));
        assertThat(result.success()).isTrue();
        assertThat(result.content()).contains("needle local").doesNotContain("needle outside", "link.txt");
    }

    @Test
    void searchContentMatches() throws Exception {
        Files.writeString(dir.resolve("a.java"), "public class Test {\n  private String name;\n}");
        Files.writeString(dir.resolve("b.txt"), "public interface Handler {\n  void handle();\n}");

        var r = tool.execute(Map.of("pattern", "public", "directory", dir.toString()));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("a.java").contains("b.txt");
    }

    @Test
    void repositorySearchSkipsGeneratedSubtreesAndHonorsExplicitDirectory() throws Exception {
        Files.writeString(dir.resolve("source.txt"), "first line\nneedle\n");
        for (String path : List.of("target/classes", "nested/node_modules/pkg", ".git/objects")) {
            Files.writeString(Files.createDirectories(dir.resolve(path)).resolve("ignored.txt"), "needle");
        }
        Files.writeString(Files.createDirectories(dir.resolve(".github")).resolve("keep.txt"), "needle");

        var project = tool.execute(Map.of("pattern", "needle", "directory", dir.toString()));
        var explicit = tool.execute(Map.of("pattern", "needle", "directory", dir.resolve("target").toString()));

        assertThat(project.content()).contains("source.txt:2: needle", "keep.txt:1: needle")
            .doesNotContain("ignored.txt");
        assertThat(explicit.content()).contains("ignored.txt:1: needle");
    }

    @Test
    void skipsAllMatchesFromAFileWithInvalidUtf8() throws Exception {
        Files.writeString(dir.resolve("valid.txt"), "first\nneedle\n");
        try (var output = Files.newOutputStream(dir.resolve("invalid.txt"))) {
            // Place the invalid byte beyond the reader's buffer so matches have already been read.
            output.write("needle\n".repeat(2_000).getBytes(StandardCharsets.UTF_8));
            output.write(0xff);
        }

        var result = new GrepTool(1).execute(Map.of("pattern", "needle", "directory", dir.toString()));

        assertThat(result.content()).isEqualTo("valid.txt:2: needle\n");
        assertThat(result.truncationInfo()).isNull();
    }

    @Test
    void caseInsensitiveByDefault() throws Exception {
        Files.writeString(dir.resolve("f.txt"), "HELLO\nworld");
        var r = tool.execute(Map.of("pattern", "hello", "directory", dir.toString()));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("HELLO");
    }

    @Test
    void filePatternFilter() throws Exception {
        Files.writeString(dir.resolve("a.java"), "public class A {}");
        Files.writeString(dir.resolve("b.txt"), "public content");
        var r = tool.execute(Map.of("pattern", "public", "directory", dir.toString(), "file_pattern", "*.txt"));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("b.txt").doesNotContain("a.java");
    }

    @Test
    void truncation() throws Exception {
        GrepTool limited = new GrepTool(2);
        for (int i = 1; i <= 5; i++) {
            Files.writeString(dir.resolve("f" + i + ".txt"), "match here");
        }
        var r = limited.execute(Map.of("pattern", "match", "directory", dir.toString()));
        assertThat(r.truncationInfo()).isNotNull();
        assertThat(r.truncationInfo().totalCount()).isEqualTo(5);
    }
}

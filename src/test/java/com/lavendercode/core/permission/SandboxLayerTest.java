package com.lavendercode.core.permission;

import com.lavendercode.core.tool.GlobTool;
import com.lavendercode.core.tool.GrepTool;
import com.lavendercode.core.tool.ToolCall;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import java.io.IOException;
import java.nio.file.*;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class SandboxLayerTest {
    private final SandboxLayer layer = new SandboxLayer();
    private final List<Path> junctions = new ArrayList<>();

    @AfterEach
    void unlinkJunctionsBeforeDeletingTempDirectories() throws IOException {
        for (Path link : junctions.reversed()) Files.deleteIfExists(link);
    }

    @Test
    void allowsPathInsideProject(@TempDir Path root) throws Exception {
        Path file = root.resolve("src/A.java");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "x");
        var ctx = ToolMetadata.from(new ToolCall("1", "read_file", Map.of("path", "src/A.java")), root);
        assertThat(layer.evaluate(ctx)).isEmpty();
    }

    @Test
    void deniesPathOutsideProject(@TempDir Path root) {
        var ctx = ToolMetadata.from(new ToolCall("1", "read_file", Map.of("path", "/etc/passwd")), root);
        assertThat(layer.evaluate(ctx)).isPresent();
        assertThat(layer.evaluate(ctx).orElseThrow()).isInstanceOf(PermissionDecision.Deny.class);
        assertThat(((PermissionDecision.Deny) layer.evaluate(ctx).orElseThrow()).source()).isEqualTo("SANDBOX");
    }

    @Test
    void deniesSymlinkEscape(@TempDir Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("project"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(outside.resolve("leak.txt"), "secret");
        Files.createDirectories(outside.resolve("existing"));
        linkDirectory(root.resolve("link"), outside);
        for (ToolCall call : List.of(
                new ToolCall("1", "read_file", Map.of("path", "link/leak.txt")),
                new ToolCall("2", "write_file", Map.of("path", "link/existing/new.txt", "content", "test")),
                new ToolCall("3", "search_content", Map.of("directory", "link/existing", "pattern", "test")))) {
            assertThat(layer.evaluate(ToolMetadata.from(call, root))).as(call.name())
                .hasValueSatisfying(decision -> assertThat(decision).isInstanceOf(PermissionDecision.Deny.class));
        }
    }

    @Test
    void searchesDoNotFollowLinkedDirectoriesInTheProject(@TempDir Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("project"));
        Path outside = Files.createDirectory(temp.resolve("outside"));
        Files.writeString(root.resolve("local.txt"), "needle local");
        Files.writeString(outside.resolve("private.txt"), "needle outside");
        linkDirectory(root.resolve("link"), outside);
        var grep = new GrepTool(20).execute(Map.of("pattern", "needle", "directory", root.toString()));
        var glob = new GlobTool(20).execute(Map.of("pattern", "*.txt", "directory", root.toString()));
        assertThat(grep.success()).isTrue();
        assertThat(glob.success()).isTrue();
        assertThat(grep.content()).contains("needle local").doesNotContain("needle outside");
        assertThat(glob.content()).contains("local.txt").doesNotContain("private.txt");
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void deniesWritesToDanglingLinks(@TempDir Path temp) throws Exception {
        Path root = Files.createDirectory(temp.resolve("project"));
        Files.createSymbolicLink(root.resolve("dangling"), temp.resolve("not-created.txt"));
        var call = new ToolCall("1", "write_file", Map.of("path", "dangling", "content", "test"));
        assertThat(layer.evaluate(ToolMetadata.from(call, root))).get()
            .isInstanceOf(PermissionDecision.Deny.class);
    }

    @Test
    void allowsAnInternalLinkAndAProjectOpenedThroughALink(@TempDir Path temp) throws Exception {
        Path project = Files.createDirectory(temp.resolve("project"));
        Path folder = Files.createDirectory(project.resolve("folder"));
        Path root = linkDirectory(temp.resolve("alias"), project);
        linkDirectory(project.resolve("link"), folder);
        var call = new ToolCall("1", "write_file", Map.of("path", "link/new/file.txt", "content", "test"));
        assertThat(layer.evaluate(ToolMetadata.from(call, root))).isEmpty();
    }

    // Junctions are available without Windows developer mode. The names are fixed test fixtures.
    private Path linkDirectory(Path link, Path target) throws Exception {
        if (!OS.WINDOWS.isCurrentOs()) return Files.createSymbolicLink(link, target);
        Path parent = link.getParent();
        Process command = new ProcessBuilder("cmd.exe", "/d", "/c", "mklink", "/J",
            link.getFileName().toString(), parent.relativize(target).toString())
            .directory(parent.toFile()).redirectErrorStream(true).start();
        assertThat(command.waitFor()).as("create test junction").isZero();
        junctions.add(link);
        assertThat(Files.isSameFile(link, target)).isTrue();
        return link;
    }

    @Test
    void allowsNewFileWithMissingParents(@TempDir Path root) {
        var ctx = ToolMetadata.from(
            new ToolCall("1", "write_file", Map.of("path", "new/nested/file.txt", "content", "x")), root);
        assertThat(layer.evaluate(ctx)).isEmpty();
    }
}

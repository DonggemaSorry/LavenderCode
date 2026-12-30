package com.lavendercode.core.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;

class ReadFileToolTest {
    @TempDir
    Path dir;

    ReadFileTool tool = new ReadFileTool(2000);

    @Test
    void readsWithLineNumbers() throws Exception {
        Files.writeString(dir.resolve("f.txt"), "a\nb\nc");
        var r = tool.execute(Map.of("path", dir.resolve("f.txt").toString()));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("1: a").contains("3: c");
    }

    @Test
    void fileNotFound() {
        var r = tool.execute(Map.of("path", dir.resolve("nope.txt").toString()));
        assertThat(r.success()).isFalse();
        assertThat(r.errorCategory()).isEqualTo("FILE_NOT_FOUND");
    }

    @Test
    void offsetAndLimit() throws Exception {
        Path f = dir.resolve("l.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 50; i++) sb.append("L").append(i).append("\n");
        Files.writeString(f, sb.toString());
        var r = tool.execute(Map.of("path", f.toString(), "offset", 10, "limit", 5));
        assertThat(r.content()).contains("10: L10").doesNotContain("15: L15");
    }

    @Test
    void truncation() throws Exception {
        Path f = dir.resolve("b.txt");
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 100; i++) sb.append("line\n");
        Files.writeString(f, sb.toString());
        ReadFileTool rt = new ReadFileTool(10);
        var r = rt.execute(Map.of("path", f.toString()));
        assertThat(r.truncationInfo()).isNotNull();
        assertThat(r.truncationInfo().totalCount()).isEqualTo(100);
    }

    @Test
    void relativePathIsResolved() throws Exception {
        Files.writeString(dir.resolve("relative.txt"), "isolated input");
        var r = tool.execute(ToolContext.empty().withCwd(dir), Map.of("path", "relative.txt"));
        assertThat(r.success()).isTrue();
        assertThat(r.content()).contains("1: isolated input");
    }

    @Test void explicitLimitCannotBypassTheConfiguredMaximumOrOverflowOffset() throws Exception {
        Path file = Files.writeString(dir.resolve("mixed.txt"), "a\r\nb\rc\n\nd");
        var reader = new ReadFileTool(2);
        var result = reader.execute(Map.of("path", file.toString(), "limit", Integer.MAX_VALUE, "offset", 2));
        assertThat(result.content()).isEqualTo("   2: b\n   3: c\n");
        assertThat(result.truncationInfo()).isEqualTo(new TruncationInfo(5, 2, 1, 2));
        var empty = reader.execute(Map.of("path", file.toString(), "offset", Integer.MAX_VALUE));
        assertThat(empty.content()).isEmpty();
        assertThat(empty.summary()).startsWith("0 行");
    }

    @Test void oversizedSingleLineCannotExhaustThePreviewOrMasqueradeAsReadBack() throws Exception {
        Path file = Files.writeString(dir.resolve("long.md"), "x".repeat(700_000) + "\r\nkeep\n");
        var result = tool.execute(Map.of("path", file.toString()));
        assertThat(result.success()).isFalse();
        assertThat(result.errorCategory()).isEqualTo("LINE_TOO_LONG");
        var later = tool.execute(Map.of("path", file.toString(), "offset", 2));
        assertThat(later.content()).isEqualTo("   2: keep\n");
    }

    @Test void previewEndsOnACompleteLineAndReportsHowToContinue() throws Exception {
        Path file = Files.writeString(dir.resolve("many.txt"), ("中".repeat(80_000) + "\n").repeat(8));
        var result = tool.execute(Map.of("path", file.toString()));
        assertThat(result.success()).isTrue();
        assertThat(result.truncationInfo()).isNotNull();
        assertThat(result.truncationInfo().totalCount()).isEqualTo(8);
        assertThat(result.truncationInfo().displayedCount()).isBetween(1, 3);
        assertThat(result.content().length()).isLessThanOrEqualTo(262144);
        assertThat(result.content()).endsWith("中\n");
    }
}

package com.lavendercode.core.tool;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class GrepTool implements Tool {
    private final int maxResults;

    public GrepTool(int maxResults) {
        this.maxResults = maxResults;
    }

    @Override
    public String name() {
        return "search_content";
    }

    @Override
    public String description() {
        return "Searches file contents for a pattern and returns matching lines with file paths.";
    }

    @Override
    public ToolParameterSchema parameters() {
        return new ToolParameterSchema("object",
            Map.of(
                "pattern", new ToolParameterSchema.PropertyDef("string", "搜索模式", null, null),
                "directory", new ToolParameterSchema.PropertyDef("string", "搜索根目录", null, null),
                "file_pattern", new ToolParameterSchema.PropertyDef("string", "限定文件 glob", null, null),
                "case_sensitive", new ToolParameterSchema.PropertyDef("boolean", "区分大小写", null, null)
            ), List.of("pattern"));
    }

    @Override
    public boolean isReadOnly() { return true; }

    @Override
    public ToolResult execute(Map<String, Object> params) {
        return execute(ToolContext.empty(), params);
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
        String pattern = (String) params.get("pattern");
        if (pattern == null || pattern.isBlank()) {
            return ToolResult.error("INVALID_PARAMETER", "pattern 为空", "pattern is null or blank");
        }

        String dirStr = (String) params.get("directory");
        Path dir = dirStr != null ? ctx.resolvePath(dirStr) : ctx.resolvePath("");

        String filePattern = params.containsKey("file_pattern") ? (String) params.get("file_pattern") : "*";
        boolean caseSensitive = params.containsKey("case_sensitive") && Boolean.TRUE.equals(params.get("case_sensitive"));

        if (!Files.isDirectory(dir)) {
            return ToolResult.error("INVALID_PARAMETER", "目录不存在·" + dir, dir.toString());
        }

        String needle = caseSensitive ? pattern : pattern.toLowerCase();

        try {
            PathMatcher fileMatcher = FileSystems.getDefault().getPathMatcher("glob:" + filePattern);
            var matches = new SearchMatches(maxResults);
            SearchTree.walk(dir, path -> {
                Path name = path.getFileName();
                // The permission pipeline checked the search root, not every symlink in the tree.
                if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        || name == null || name.toString().startsWith(".")) {
                    return;
                }
                Path relative = dir.relativize(path);
                if ((!fileMatcher.matches(name) && !fileMatcher.matches(relative)) || isLikelyBinary(path)) {
                    return;
                }
                collectMatches(path, relative, needle, caseSensitive, matches);
            });
            return matches.toResult("处匹配");
        } catch (IOException e) {
            return ToolResult.error("TOOL_ERROR", "搜索失败", e.getMessage());
        }
    }

    private void collectMatches(Path path, Path relative, String needle, boolean caseSensitive, SearchMatches matches) {
        List<String> preview = new ArrayList<>();
        int previewLimit = matches.remaining();
        int fileMatchCount = 0;
        try (var reader = Files.newBufferedReader(path)) {
            int lineNumber = 0;
            String line;
            while ((line = reader.readLine()) != null) {
                lineNumber++;
                String searchable = caseSensitive ? line : line.toLowerCase();
                if (searchable.contains(needle)) {
                    fileMatchCount++;
                    if (preview.size() < previewLimit) {
                        preview.add(relative + ":" + lineNumber + ": " + line);
                    }
                }
            }
        } catch (IOException ignored) {
            return; // Skip matches from unreadable files, including partially decoded files.
        }
        matches.addFileMatches(preview, fileMatchCount);
    }

    private boolean isLikelyBinary(Path path) {
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buf = new byte[512];
            int n = in.read(buf);
            for (int i = 0; i < n; i++) {
                if (buf[i] == 0) return true;
            }
            return false;
        } catch (IOException e) {
            return true;
        }
    }
}

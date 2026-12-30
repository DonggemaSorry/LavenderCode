package com.lavendercode.core.tool;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

public class ReadFileTool implements Tool {
    // Bound materialization independently of configured line count, including on minified files.
    private static final int MAX_PREVIEW_CHARS = 256 * 1024;
    private final int maxLines;

    public ReadFileTool(int maxLines) {
        this.maxLines = maxLines;
    }

    public ReadFileTool() {
        this(2000);
    }

    @Override
    public String name() {
        return "read_file";
    }

    @Override
    public String description() {
        return "Reads a file from the local filesystem and returns its content with line numbers.";
    }

    @Override
    public ToolParameterSchema parameters() {
        return new ToolParameterSchema("object",
            Map.of(
                "path", new ToolParameterSchema.PropertyDef("string", "文件路径（相对路径将基于工作目录解析）", null, null),
                "offset", new ToolParameterSchema.PropertyDef("integer", "起始行号(1-based)", null, null),
                "limit", new ToolParameterSchema.PropertyDef("integer", "最大读取行数", null, null)
            ), List.of("path"));
    }

    @Override
    public boolean isReadOnly() { return true; }

    @Override
    public ToolResult execute(Map<String, Object> params) {
        return execute(ToolContext.empty(), params);
    }

    @Override
    public ToolResult execute(ToolContext ctx, Map<String, Object> params) {
        if (!(params.get("path") instanceof String pathStr) || pathStr.isBlank()) {
            return ToolResult.error("INVALID_PARAMETER", "路径无效", "path is null or blank");
        }
        Path path = ctx.resolvePath(pathStr);
        if (!Files.exists(path)) {
            return ToolResult.error("FILE_NOT_FOUND", "文件不存在·" + pathStr, pathStr);
        }
        if (!Files.isReadable(path)) {
            return ToolResult.error("FILE_NOT_READABLE", "文件不可读·" + pathStr, pathStr);
        }

        if (!Files.isRegularFile(path)) {
            return ToolResult.error("FILE_NOT_READABLE", "只能读取普通文件", pathStr);
        }
        int offset = positiveInt(params.get("offset"), 1);
        int limit = Math.min(maxLines, positiveInt(params.get("limit"), maxLines));
        if (offset < 1 || limit < 1) {
            return ToolResult.error("INVALID_PARAMETER", "offset 和 limit 应为正整数", "");
        }
        var preview = new Preview(offset, limit);
        try (var reader = Files.newBufferedReader(path)) {
            char[] buffer = new char[8192];
            int n;
            while ((n = reader.read(buffer)) >= 0) {
                ctx.checkActive();
                preview.accept(buffer, n);
                if (preview.full && preview.displayed == 0) {
                    return ToolResult.error("LINE_TOO_LONG", "单行过长，请按内容搜索或跳至下一行", pathStr);
                }
            }
            preview.endLine();
            String summary = preview.displayed + " 行·" + path.getFileName();
            if ((long) offset - 1 + preview.displayed < preview.total) {
                var info = new TruncationInfo(preview.total, preview.displayed, offset - 1, limit);
                return ToolResult.success(summary, preview.text.toString(), info);
            }
            return ToolResult.success(summary, preview.text.toString());
        } catch (IOException e) {
            return ToolResult.error("TOOL_ERROR", "读取失败", e.getMessage());
        }
    }

    private static int positiveInt(Object value, int fallback) {
        if (value == null) return fallback;
        if (!(value instanceof Number n) || n.doubleValue() != n.intValue()) return -1;
        return n.intValue();
    }

    // Count every line for pagination, retaining only complete requested lines. readLine() itself
    // can allocate an unbounded string, so consume UTF-8 through a fixed-size character buffer.
    private static final class Preview {
        final StringBuilder text = new StringBuilder();
        final int offset, limit;
        int total, displayed, lineStart;
        boolean full, started, collecting, afterCR;

        Preview(int offset, int limit) {
            this.offset = offset;
            this.limit = limit;
        }

        void accept(char[] buffer, int n) {
            for (int i = 0; i < n; i++) {
                char c = buffer[i];
                if (afterCR && c == '\n') {
                    afterCR = false;
                    continue;
                }
                afterCR = c == '\r';
                if (!started) {
                    started = true;
                    if (total < Integer.MAX_VALUE) total++;
                    collecting = total >= offset && displayed < limit && !full;
                    if (collecting) {
                        lineStart = text.length();
                        if (total < 10) text.append("   ");
                        else if (total < 100) text.append("  ");
                        else if (total < 1000) text.append(" ");
                        text.append(total).append(": ");
                    }
                }
                if (collecting && text.length() >= MAX_PREVIEW_CHARS - 1) {
                    text.setLength(lineStart);
                    collecting = false;
                    full = true;
                }
                if (c == '\r' || c == '\n') endLine();
                else if (collecting) text.append(c);
            }
        }

        void endLine() {
            if (collecting) {
                text.append('\n');
                displayed++;
            }
            collecting = false;
            started = false;
        }
    }
}

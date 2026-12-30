package com.lavendercode;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/** Check only fixed filenames before parsing configuration, expanding env or running plugins.
 * Trust is per invocation. It is deliberately never inferred from repository content. */
final class StartupTrust {
    private static final List<String> PROJECT_INPUTS = List.of(
            ".LavenderCode.yaml", ".lavendercode/hooks.yaml",
            ".lavendercode/permissions.yaml", ".lavendercode/permissions.local.yaml",
            ".lavendercode/agents", ".lavendercode/skills", ".lavendercode/memory",
            "LAVENDERCODE.md", ".lavendercode/LAVENDERCODE.md");

    private StartupTrust() {}

    static List<String> inputs(Path root, boolean explicitConfig) {
        var paths = new ArrayList<String>();
        if (!explicitConfig) paths.add("config.yaml");
        paths.addAll(PROJECT_INPUTS);
        // Inaccessible paths do not count as a confirmed absence.
        return paths.stream().filter(p -> !Files.notExists(root.resolve(p), LinkOption.NOFOLLOW_LINKS)).toList();
    }

    static boolean confirm(Path root, boolean explicitConfig) {
        List<String> paths = inputs(root, explicitConfig);
        if (paths.isEmpty()) return true;
        String location = root.toString().replaceAll("[\\p{Cc}\\p{Cf}]", "?");
        System.err.println("启动前请检查项目来源和以下配置 " + location);
        paths.forEach(path -> System.err.println("  " + path));
        System.err.println("项目配置可能启动进程、联网、修改权限或向模型发送内容。"
                + "请先核对命令、服务地址和可用凭据。仅信任本次启动可用 --trust-project。");
        var console = System.console();
        if (console == null) return false;
        return "trust".equals(console.readLine("输入 trust 继续，其他输入退出 > "));
    }
}

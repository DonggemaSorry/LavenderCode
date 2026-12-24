package com.lavendercode.core.prompt;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

public class EnvironmentInfoCollector {
    public static String collect(String modelName, String appVersion) {
        return collect(modelName, appVersion, System.getProperty("user.dir"));
    }

    static String collect(String modelName, String appVersion, String workingDirectory) {
        var lines = new ArrayList<String>();
        lines.add("## Environment");
        lines.add("- Working directory: " + escape(workingDirectory));
        lines.add("- Platform: " + System.getProperty("os.name"));
        lines.add("- Date: " + LocalDate.now());
        String git = collectGitStatus(workingDirectory);
        if (git != null) lines.add("- Git status: " + git);
        lines.add("- Application version: " + appVersion);
        lines.add("- Current model: " + modelName);
        return String.join("\n", lines);
    }

    private static String collectGitStatus(String workingDirectory) {
        try {
            var pb = new ProcessBuilder("git", "status", "--short", "--branch")
                .directory(new File(workingDirectory))
                .redirectErrorStream(true);
            Process p = pb.start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                return null;
            }
            if (p.exitValue() != 0) return null;
            return out.isEmpty() ? "clean" : out;
        } catch (Exception e) {
            return null;
        }
    }

    private static String escape(String path) {
        if (path == null) return "unknown";
        return path.replace("\\", "/");
    }
}

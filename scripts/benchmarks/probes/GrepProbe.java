import com.lavendercode.core.tool.GrepTool;
import java.nio.file.*;
import java.util.Map;

class GrepProbe {
    public static void main(String[] args) throws Exception {
        Path root = Files.createDirectory(Path.of("repo")).toAbsolutePath();
        for (var file : new String[]{"src/Main.java", "target/Copy.java", ".git/Cache.java", "sub/node_modules/Lib.java"}) {
            var path = root.resolve(file);
            Files.createDirectories(path.getParent());
            Files.writeString(path, "line one\nNeedle");
        }
        var grep = new GrepTool(100);
        var result = grep.execute(Map.of("directory", root.toString(), "pattern", "needle"));
        if (!result.success() || !result.content().contains("Main.java:2: Needle")
                || result.content().lines().count() != 1) throw new AssertionError(result);
        var direct = grep.execute(Map.of("directory", root.resolve("target").toString(), "pattern", "Needle"));
        if (!direct.content().contains("Copy.java")) throw new AssertionError("explicit root");
        var exact = grep.execute(Map.of("directory", root.toString(), "pattern", "needle", "case_sensitive", true));
        if (!exact.content().isBlank()) throw new AssertionError("case sensitive");
    }
}

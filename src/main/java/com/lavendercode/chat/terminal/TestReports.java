package com.lavendercode.chat.terminal;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import static com.lavendercode.chat.terminal.TaskEvidence.Outcome;

/** Accept only this invocation's Surefire, Failsafe or Gradle reports in the tested workspace. */
final class TestReports {
    private record Stamp(Object key, FileTime modified, long size) {}
    private final Map<Path, Stamp> before;
    private final Set<Path> modules = new HashSet<>();
    private final List<String> reportDirs;

    private TestReports(Path directory, TaskInputs inputs, boolean maven, boolean verify) throws IOException {
        reportDirs = !maven ? List.of("build/test-results/test")
            : verify ? List.of("target/surefire-reports", "target/failsafe-reports")
                     : List.of("target/surefire-reports");
        Set<String> descriptors = maven ? Set.of("pom.xml") : Set.of("build.gradle", "build.gradle.kts");
        for (String file : inputs.files().keySet()) {
            Path path = Path.of(file);
            if (descriptors.contains(path.getFileName().toString())) {
                modules.add(directory.resolve(path).getParent());
            }
        }
        before = collect();
    }

    static TestReports capture(Path directory, TaskInputs inputs, String command) throws IOException {
        if (command == null || inputs == null) return null;
        return switch (TestSummary.executable(command)) {
            case "mvn", "mvnw" -> new TestReports(directory, inputs, true,
                List.of(command.split("\\s+")).contains("verify"));
            case "gradle", "gradlew" -> new TestReports(directory, inputs, false, false);
            default -> null;
        };
    }

    private Map<Path, Stamp> collect() throws IOException {
        var reports = new HashMap<Path, Stamp>();
        for (Path module : modules) {
            for (String relative : reportDirs) {
                Path dir = module.resolve(relative);
                if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!dir.toRealPath().equals(dir.toAbsolutePath().normalize())) {
                    throw new IOException("测试报告目录包含符号链接");
                }
                try (var entries = Files.newDirectoryStream(dir, "TEST-*.xml")) {
                    for (Path path : entries) {
                        var attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                        if (attrs.isRegularFile()) {
                            reports.put(path, new Stamp(attrs.fileKey(), attrs.lastModifiedTime(), attrs.size()));
                        }
                    }
                }
            }
        }
        return reports;
    }

    private Path moduleOf(Path file) {
        for (Path parent = file.getParent(); parent != null; parent = parent.getParent()) {
            if (modules.contains(parent)) return parent;
        }
        return null;
    }

    record Run(TestSummary summary, Set<Path> testedModules, Set<Path> modules, String reportId) {
        boolean covers(Path file) {
            for (Path parent = file.getParent(); parent != null; parent = parent.getParent()) {
                if (modules.contains(parent)) return testedModules.contains(parent);
            }
            return false;
        }
    }

    Run result() throws IOException {
        if (modules.isEmpty()) return null;
        int total = 0;
        long remaining = TaskChanges.SNAPSHOT_LIMIT;
        Set<Path> tested = new HashSet<>();
        var fresh = new TreeMap<>(collect());
        fresh.entrySet().removeIf(report -> report.getValue().equals(before.get(report.getKey())));
        if (fresh.isEmpty()) return new Run(TestSummary.UNKNOWN, tested, modules, null);
        // Identify this invocation's report paths and file stamps without storing test output.
        String reportId = TaskChanges.hash(fresh.toString().getBytes(StandardCharsets.UTF_8));
        for (var report : fresh.entrySet()) {
            var path = report.getKey();
            remaining -= report.getValue().size();
            if (remaining < 0) return new Run(TestSummary.UNKNOWN, tested, modules, reportId);
            TestSummary counts = read(path);
            if (counts.outcome() == Outcome.FAILED || counts.outcome() == Outcome.NO_EVIDENCE) {
                return new Run(counts, tested, modules, reportId);
            }
            if (counts.executed() > 0) {
                total = Math.addExact(total, counts.executed());
                tested.add(moduleOf(path));
            }
        }
        return new Run(TestSummary.passed(total), tested, modules, reportId);
    }

    private static TestSummary read(Path path) throws IOException {
        var factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            var xml = factory.createXMLStreamReader(input);
            try {
                if (xml.nextTag() != XMLStreamConstants.START_ELEMENT || !"testsuite".equals(xml.getLocalName())) {
                    return TestSummary.UNKNOWN;
                }
                int tests = count(xml, "tests", -1);
                int skipped = count(xml, "skipped", 0);
                int failures = count(xml, "failures", 0);
                int errors = count(xml, "errors", 0);
                if (tests < 0 || skipped < 0 || failures < 0 || errors < 0 || skipped > tests) {
                    return TestSummary.UNKNOWN;
                }
                if (failures > 0 || errors > 0) return TestSummary.FAILED;
                while (xml.hasNext()) xml.next(); // incomplete reports cannot prove success
                return TestSummary.passed(tests - skipped);
            } finally {
                xml.close();
            }
        } catch (XMLStreamException | NumberFormatException invalid) {
            return TestSummary.UNKNOWN;
        }
    }

    private static int count(XMLStreamReader xml, String key, int fallback) {
        String value = xml.getAttributeValue(null, key);
        return value == null ? fallback : Integer.parseInt(value);
    }
}

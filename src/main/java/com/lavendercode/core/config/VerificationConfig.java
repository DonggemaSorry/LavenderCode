package com.lavendercode.core.config;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Set;

/** Opt-in, fixed test commands. They still need the command tool and normal permission checks. */
public record VerificationConfig(String command, @JsonProperty("max_checks") Integer maxChecks) {
    private static final Set<String> COMMANDS = Set.of(
        "mvn test", "mvn verify", "mvn -o test", "mvn -o verify",
        "./mvnw test", "./mvnw verify", "mvnw.cmd test", "mvnw.cmd verify",
        "gradle test", "./gradlew test", "gradlew.bat test",
        "npm test", "pnpm test", "yarn test", "go test ./...", "go test -v -count=1 ./...",
        "cargo test", "dotnet test",
        "pytest", "python -m pytest", "python3 -m pytest", "python -m unittest");

    public VerificationConfig {
        if (command == null || !COMMANDS.contains(command)) {
            throw new IllegalArgumentException("自动验证仅支持固定的测试命令，详见 README");
        }
        if (maxChecks == null) maxChecks = 2;
        if (maxChecks < 1 || maxChecks > 5) throw new IllegalArgumentException("max_checks 需要在 1 到 5 之间");
    }
}

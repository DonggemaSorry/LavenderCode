package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;
import com.lavendercode.core.tool.ToolResult;
import com.lavendercode.core.config.VerificationConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class VerificationSummaryTest {
    @TempDir Path root;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "mvn test | Tests run: 0, Failures: 0, Errors: 0, Skipped: 0 | REQUIRED",
        "mvn test | Tests run: 2, Failures: 0, Errors: 0, Skipped: 2 | REQUIRED",
        "mvn test | Tests run: 1, Failures: 1, Errors: 0, Skipped: 0 | FAILED",
        "mvn test | Tests run: 8, Failures: 0, Errors: 0, Skipped: 1 | VERIFIED",
        "pytest -x | === 2 passed in 0.09s === | VERIFIED",
        "pytest | 1 skipped in 0.06s | REQUIRED",
        "python -m unittest | Ran 0 tests in 0.1s | REQUIRED",
        "npm test | Tests: 2 passed, 2 total | VERIFIED",
        "npm test | Test Suites: 2 passed, 2 total | REQUIRED",
        "pnpm test | Tests  1 passed (1) | VERIFIED",
        "npm test | random log 7 passed | REQUIRED",
        "npm test | no tests found | REQUIRED",
        "cargo test | test result: ok. 4 passed; 0 failed | VERIFIED",
        "cargo test | test result: ok. 0 passed; 0 failed | REQUIRED",
        "go test ./... | ? example [no test files] | REQUIRED",
        "go test -v ./... | --- PASS: TestExample (0.01s) | VERIFIED",
        "go test -v ./... | --- PASS: TestExample (0.01s) (cached) | REQUIRED",
        "dotnet test | Passed! - Failed: 0, Passed: 2, Skipped: 1, Total: 3 | VERIFIED",
        "ctest | 100% tests passed, 0 tests failed out of 6 | VERIFIED",
        "gradle test | BUILD SUCCESSFUL | REQUIRED",
        "mvn test | BUILD SUCCESS | REQUIRED",
        "npm test | exit 0 | REQUIRED"
    })
    void requiresPositiveEvidenceForTheSelectedRunner(String command, String output, String verdict) {
        var evidence = new TaskEvidence(root);
        evidence.recordBatch(List.of(new ToolCall("check", "execute_command", Map.of("command", command))),
            List.of(ToolResult.success("exit 0", output)));
        assertThat(evidence.acceptance(null).name()).isEqualTo(verdict);
    }

    @Test
    void countsTestCasesWithoutAddingSuitesOrFiles() {
        assertThat(TestSummary.parse("npm test", "Test Suites: 1 passed, 1 total\nTests: 2 passed, 2 total")
            .executed()).isEqualTo(2);
        assertThat(TestSummary.parse("pnpm test", "Test Files  3 passed (3)\nTests  8 passed (8)")
            .executed()).isEqualTo(8);
    }

    @Test
    void goCanBeConfiguredToProduceEvidenceWithoutCache() {
        assertThat(new VerificationConfig("go test -v -count=1 ./...", null).maxChecks()).isEqualTo(2);
    }

    @Test void conflictingRunnerSummariesCannotProduceAVerifiedTask() {
        for (var item : Map.of(
                "go test -v ./...", "--- PASS: TestOne (0.01s)\n--- FAIL: TestTwo (0.02s)\nFAIL",
                "python -m unittest", "fixture OK\nRan 2 tests in 0.01s\nFAILED (failures=1)",
                "dotnet test", "Failed! - Failed: 1, Passed: 4, Skipped: 0, Total: 5",
                "ctest", "100% tests passed, 0 tests failed out of 6\nThe following tests did not run:\n1 - only (Skipped)",
                "mvn test", "Tests run: 3, Failures: 0, Errors: 0, Skipped: 0\n[INFO] BUILD FAILURE"
            ).entrySet()) {
            assertThat(TestSummary.parse(item.getKey(), item.getValue()).outcome())
                    .as(item.getKey()).isNotEqualTo(TaskEvidence.Outcome.PASSED);
        }
    }
}

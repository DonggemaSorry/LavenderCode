package com.lavendercode.chat.terminal;

import com.lavendercode.core.tool.ToolCall;

import java.io.IOException;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Path;
import java.util.Set;

/** One observation per serial, mutating invocation. Read-only tools never enter this path. */
record ToolObservation(ToolCall call, Path root, Path session, Path target,
                       TaskInputs before, TestReports reports) {
    record Result(Set<String> changes, TaskInputs after, TestReports.Run tests) {
        static final Result UNOBSERVED = new Result(Set.of(), null, null);
    }

    static ToolObservation start(ToolCall call, Path root, Path session, Path target, TaskInputs git) {
        try {
            var before = git != null ? git : TaskInputs.scan(root, session, target);
            var reports = TestReports.capture(root, before, TaskEvidence.verificationCommand(call));
            return new ToolObservation(call, root, session, target, before, reports);
        } catch (IOException | DirectoryIteratorException | SecurityException unavailable) {
            return new ToolObservation(call, root, session, target, null, null);
        }
    }

    Result finish(TaskInputs git) {
        if (before == null) return Result.UNOBSERVED;
        try {
            var after = before.git() ? git : TaskInputs.scan(root, session, target);
            if (after == null) return Result.UNOBSERVED;
            var tests = reports == null ? null : reports.result();
            return new Result(before.differences(after), after, tests);
        } catch (IOException | DirectoryIteratorException | SecurityException | ArithmeticException unavailable) {
            return Result.UNOBSERVED;
        }
    }
}

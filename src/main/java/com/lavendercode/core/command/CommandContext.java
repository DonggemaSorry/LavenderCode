package com.lavendercode.core.command;

import java.nio.file.Path;
import java.util.List;

public interface CommandContext {
    String currentModeLabel();
    int totalInputTokens();
    int totalOutputTokens();
    default String usageReport() { return ""; }
    int toolCount();
    int memoryEntryCount();
    String modelName();
    Path workingDirectory();
    List<String> memoryFileNames();
    String sessionId();
    Path sessionArchivePath();
    void printMessage(String text);
    void enterPlanMode();
    void exitPlanToDefault();
    void clearAndNewSession();
    void triggerCompact();
    void openSessionList();
    default void continueTask(String args) { printMessage("[没有可继续的任务]"); }
    default void showTaskChanges(String command, String args) { printMessage("[没有任务变更记录]"); }
    void shutdown();
    void injectUserMessage(String text);
    String hookRules();

    default com.lavendercode.core.worktree.WorktreeManager worktreeManager() { return null; }
    default com.lavendercode.core.team.TeamManager teamManager() { return null; }
    default Path activeCwd() { return null; }
    default void setActiveCwd(Path cwd) {}
}

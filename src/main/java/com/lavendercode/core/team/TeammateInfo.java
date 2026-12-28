package com.lavendercode.core.team;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.nio.file.Path;

@JsonIgnoreProperties(ignoreUnknown = true)
public record TeammateInfo(
    String name,
    String agentId,
    String agentType,
    String model,
    Path worktreePath,
    String branch,
    BackendType backendType,
    String paneId,
    Boolean isActive,
    boolean planModeRequired,
    Path sessionDir
) {
    public static TeammateInfo leadPlaceholder() {
        return new TeammateInfo(
            "lead", "lead", "", "", null, "",
            BackendType.IN_PROCESS, "", null, false, null);
    }

    public boolean isEffectivelyActive() {
        return isActive == null || Boolean.TRUE.equals(isActive);
    }

    /** A process can reuse a persisted task ID. Check the owner before acting on it. */
    public boolean owns(String team, com.lavendercode.core.task.BackgroundTask task) {
        return task != null && task.id().equals(agentId) && task.name().equals(name)
            && task.origin() != null && team.equals(task.origin().team());
    }
}

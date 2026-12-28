package com.lavendercode.core.team;

import com.lavendercode.core.task.AgentNameRegistry;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.worktree.WorktreeManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

public final class TeamManager {
    private final ReentrantLock lock = new ReentrantLock();
    private final Map<String, Team> teams = new HashMap<>();
    private final Path teamsRoot;
    private final WorktreeManager worktreeManager;
    private final TaskManager taskManager;
    private final AgentNameRegistry registry;

    public TeamManager(
            Path homeDir,
            WorktreeManager worktreeManager,
            TaskManager taskManager,
            AgentNameRegistry registry) {
        this.worktreeManager = worktreeManager;
        this.taskManager = taskManager;
        this.registry = registry == null ? new AgentNameRegistry() : registry;
        this.teamsRoot = homeDir.resolve(".lavendercode").resolve("teams");
        try {
            Files.createDirectories(teamsRoot);
        } catch (IOException e) {
            throw new IllegalStateException("无法创建团队目录: " + teamsRoot, e);
        }
        scanExisting();
    }

    public Path teamsRoot() {
        return teamsRoot;
    }

    public AgentNameRegistry registry() {
        return registry;
    }

    public WorktreeManager worktreeManager() {
        return worktreeManager;
    }

    public TaskManager taskManager() {
        return taskManager;
    }

    private void scanExisting() {
        if (!Files.isDirectory(teamsRoot)) {
            return;
        }
        try (Stream<Path> dirs = Files.list(teamsRoot)) {
            dirs.filter(Files::isDirectory).forEach(dir -> {
                Path cfg = dir.resolve("config.json");
                if (!Files.exists(cfg)) {
                    return;
                }
                try {
                    Team t = Team.load(cfg);
                    teams.put(t.sanitizedName(), t);
                } catch (Exception e) {
                    System.err.println("跳过损坏的团队配置: " + cfg + " — " + e.getMessage());
                }
            });
        } catch (IOException e) {
            System.err.println("扫描团队目录失败: " + e.getMessage());
        }
    }

    public Team create(String rawName, String agentTypeIgnored) {
        lock.lock();
        try {
            String sanitized = TeamName.sanitize(rawName);
            sanitized = TeamName.ensureUnique(sanitized, Set.copyOf(teams.keySet()));
            BackendType backend = BackendFactory.detect();
            if (backend != BackendType.IN_PROCESS) {
                // 刀1：未强制 in-process 且检出窗格后端 → 明确失败
                BackendFactory.requireImplemented(backend);
            }
            Path configDir = teamsRoot.resolve(sanitized);
            Files.createDirectories(configDir);
            Path configPath = configDir.resolve("config.json");
            List<TeammateInfo> members = new ArrayList<>();
            members.add(TeammateInfo.leadPlaceholder());
            Team team = new Team(
                rawName.trim(), sanitized, "lead", backend, "",
                Instant.now(), configDir, configPath, members);
            team.saveAtomic();
            teams.put(sanitized, team);
            return team;
        } catch (IOException e) {
            throw new IllegalStateException("创建团队失败: " + e.getMessage(), e);
        } finally {
            lock.unlock();
        }
    }

    public Optional<Team> get(String nameOrSanitized) {
        String key;
        try {
            key = TeamName.sanitize(nameOrSanitized);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        lock.lock();
        try {
            Team t = teams.get(key);
            if (t != null) {
                return Optional.of(t);
            }
            // 也试原始 sanitized 已存在 map key
            return Optional.ofNullable(teams.get(nameOrSanitized));
        } finally {
            lock.unlock();
        }
    }

    public List<Team> list() {
        lock.lock();
        try {
            return teams.values().stream()
                .sorted(Comparator.comparing(Team::sanitizedName))
                .toList();
        } finally {
            lock.unlock();
        }
    }

    public void delete(String nameOrSanitized, boolean force) {
        lock.lock();
        try {
            Team team = get(nameOrSanitized).orElseThrow(() -> new TeamNotFoundException(nameOrSanitized));
            // Never hold the member lock while waiting for the worker's finally block.
            if (force) requestStops(team);
            team.deleteWhenStable(() -> cleanup(team, force));
            teams.remove(team.sanitizedName());
        } catch (IOException e) {
            throw new IllegalStateException("团队记录无法读取，已停止删除", e);
        } finally {
            lock.unlock();
        }
    }

    private void requestStops(Team team) {
        if (taskManager == null) return;
        var stopping = new ArrayList<TeammateInfo>();
        for (var m : team.membersView()) {
            if ("lead".equals(m.name()) || m.agentId() == null || !m.isEffectivelyActive()) continue;
            var task = taskManager.get(m.agentId());
            if (m.owns(team.sanitizedName(), task) && !task.isTerminated()) {
                taskManager.stop(m.agentId());
                stopping.add(m);
            }
        }
        for (var m : stopping) {
            if (!taskManager.awaitTermination(m.agentId(), 500)) {
                throw new IllegalStateException("已请求停止，队员仍在运行，保留工作区 " + m.name());
            }
        }
    }

    private void cleanup(Team team, boolean force) {
        var members = team.membersView().stream().filter(m -> !"lead".equals(m.name())).toList();
        Path config = teamsRoot.resolve(team.sanitizedName()).toAbsolutePath().normalize();
        if (!config.getParent().equals(teamsRoot.toAbsolutePath().normalize())
                || !config.equals(team.configDir().toAbsolutePath().normalize())
                || Files.isSymbolicLink(config)) {
            throw new IllegalStateException("团队目录不匹配，已停止清理");
        }
        var workspaces = new ArrayList<WorktreeManager.TeamCheckout>();
        for (var m : members) {
            var task = taskManager == null || m.agentId() == null ? null : taskManager.get(m.agentId());
            boolean owned = m.owns(team.sanitizedName(), task);
            if ((m.isEffectivelyActive() && (!force || !owned)) || (owned && !task.isTerminated())) {
                throw new TeamHasActiveMembersException(team.sanitizedName() + "/" + m.name());
            }
            if (m.worktreePath() == null) continue;
            if (worktreeManager == null) {
                throw new IllegalStateException("请在原项目中检查队员 " + m.name() + " 的工作区 " + m.worktreePath());
            }
            String slug = "team-" + team.sanitizedName() + "/" + m.name();
            workspaces.add(new WorktreeManager.TeamCheckout(slug, m.worktreePath(), m.branch()));
        }
        if (!workspaces.isEmpty()) worktreeManager.removeMergedTeamWorktrees(workspaces);

        // Only the team-owned metadata is ours to delete. Member session directories are
        // handled by normal session retention, never by recursive deletion of a stored path.
        try {
            List<Path> paths;
            try (Stream<Path> walk = Files.walk(config)) {
                paths = walk.sorted(Comparator.reverseOrder()).toList();
            }
            Path record = config.resolve("config.json");
            for (Path path : paths) {
                if (!path.equals(config) && !path.equals(record)) Files.deleteIfExists(path);
            }
            Files.deleteIfExists(record);
            Files.deleteIfExists(config);
        } catch (IOException e) {
            throw new IllegalStateException("团队清理未完成 " + config + " · " + e.getMessage(), e);
        }
        for (var m : members) {
            if (registry.resolve(m.name()).filter(id -> id.equals(m.agentId())).isPresent()) {
                registry.unregister(m.name());
            }
        }
    }
}

package com.lavendercode.chat.terminal;

import com.lavendercode.chat.session.SessionRestorer;
import com.lavendercode.core.provider.Message;
import com.lavendercode.core.subagent.AgentDefinition;
import com.lavendercode.core.subagent.SubAgentLauncher;
import com.lavendercode.core.subagent.SubAgentServices;
import com.lavendercode.core.task.BackgroundTask;
import com.lavendercode.core.task.TaskManager;
import com.lavendercode.core.team.IncomingMailHook;
import com.lavendercode.core.team.Mailbox;
import com.lavendercode.core.team.Team;
import com.lavendercode.core.team.TeamManager;
import com.lavendercode.core.team.TeammateContext;
import com.lavendercode.core.team.TeammateInfo;
import com.lavendercode.core.team.TeammateResumeHandler;
import com.lavendercode.core.tool.ToolContext;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

public final class DefaultTeammateResumeHandler implements TeammateResumeHandler {
    private final TeamManager teamManager;
    private final SubAgentServices services;
    private final ConcurrentHashMap<String, Object> resumeLocks = new ConcurrentHashMap<>();

    public DefaultTeammateResumeHandler(TeamManager teamManager, SubAgentServices services) {
        this.teamManager = teamManager;
        this.services = services;
    }

    @Override
    public void resumeIfStopped(Team team, TeammateInfo member, String message) throws Exception {
        String lockKey = team.sanitizedName() + "/" + member.name();
        Object monitor = resumeLocks.computeIfAbsent(lockKey, k -> new Object());
        synchronized (monitor) {
            TeammateInfo current = team.findMember(member.name()).orElse(member);
            TaskManager tm = teamManager.taskManager();
            if (tm == null) {
                throw new IllegalStateException("TaskManager 未配置，无法 resume");
            }
            BackgroundTask existing = tm.get(current.agentId());
            if (existing != null && !existing.isTerminated()) {
                return;
            }

            Path jsonl = current.sessionDir() == null
                ? null
                : current.sessionDir().resolve("conversation.jsonl");
            List<Message> hist = (jsonl != null && java.nio.file.Files.exists(jsonl))
                ? SessionRestorer.parseMessages(jsonl)
                : List.of();
            AtomicBoolean cancel = new AtomicBoolean(false);
            AtomicReference<List<Message>> out = new AtomicReference<>();
            boolean fork = "__fork__".equals(current.agentType());
            AgentDefinition role = fork ? AgentDefinition.forkBase(message)
                : services.catalog().resolve(current.agentType());
            if (role == null) throw new IllegalStateException("队员角色已不可用: " + current.agentType());
            AgentDefinition def = role.forTeammate(current.planModeRequired());
            ToolContext ctx = current.worktreePath() == null
                ? ToolContext.empty()
                : ToolContext.empty().withCwd(current.worktreePath());
            AtomicReference<String> agentIdRef = new AtomicReference<>();
            CountDownLatch idReady = new CountDownLatch(1);
            String oldId = current.agentId();
            Callable<String> agentWork = SubAgentLauncher.buildWork(
                services, def, message, fork, true, hist, cancel, out, ctx);
            Callable<String> work = () -> {
                if (!idReady.await(10, TimeUnit.SECONDS) || agentIdRef.get() == null) {
                    throw new IllegalStateException("队员身份恢复未完成");
                }
                String aid = agentIdRef.get();
                TeammateContext.set(new TeammateContext(
                    team.sanitizedName(), current.name(), aid, false));
                IncomingMailHook.set(IncomingMailHook.forTeammate(team, aid));
                try {
                    return agentWork.call();
                } finally {
                    try {
                        team.setMemberActive(current.name(), false);
                    } finally {
                        IncomingMailHook.clear();
                        com.lavendercode.core.team.PlanApprovalState.clear();
                        TeammateContext.clear();
                    }
                }
            };
            String newId = tm.launch(work, current.name(), hist, out, cancel);
            try {
                new Mailbox(team.configDir()).migrateUnread(oldId, newId);
                team.resumeMember(current.name(), oldId, newId);
                teamManager.registry().register(current.name(), newId);
                agentIdRef.set(newId);
            } finally {
                idReady.countDown();
            }
        }
    }
}

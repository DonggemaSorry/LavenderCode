package com.lavendercode.core.team;

import com.lavendercode.core.task.TaskStatus;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;

public record TeammateContext(String teamName, String memberName, String agentId, boolean isLead) {
    private static final ThreadLocal<TeammateContext> TL = new ThreadLocal<>();

    public static void set(TeammateContext c) {
        TL.set(c);
    }

    public static TeammateContext get() {
        return TL.get();
    }

    public static void clear() {
        TL.remove();
    }

    /** Initial dispatch and follow-ups share the same cleanup and terminal notification. */
    public static String run(Team team, String member, String id, String sessionId, AtomicBoolean cancel,
                             Callable<String> work) throws Exception {
        set(new TeammateContext(team.sanitizedName(), member, id, false));
        Throwable failure = null;
        try {
            IncomingMailHook.set(IncomingMailHook.forTeammate(team, id));
            return work.call();
        } catch (Exception | Error problem) {
            failure = problem;
            throw problem;
        } finally {
            try {
                team.setMemberActive(member, false);
                TaskStatus status = TaskStatus.terminal(cancel.get(), failure);
                new Mailbox(team.configDir()).write("lead", MailMessage.text(member, "lead",
                    member + " " + status, "Task " + id + " " + status).forSession(sessionId));
            } catch (Exception e) {
                System.getLogger(TeammateContext.class.getName()).log(System.Logger.Level.WARNING,
                    "队员 {0} 的状态通知未能保存，请核查任务 {1}", member, id);
            } finally {
                IncomingMailHook.clear();
                PlanApprovalState.clear();
                clear();
            }
        }
    }
}

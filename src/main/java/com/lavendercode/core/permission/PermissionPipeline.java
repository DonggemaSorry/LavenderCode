package com.lavendercode.core.permission;

import com.lavendercode.core.subagent.ToolFilter;
import com.lavendercode.core.team.TeammateContext;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

public final class PermissionPipeline implements PermissionEvaluator {

    private final List<PermissionLayer> layers;
    private final HitlGate hitlGate;
    private final Supplier<PermissionMode> modeSupplier;
    private volatile SessionApprovals sessionApprovals = new SessionApprovals();

    private PermissionPipeline(List<PermissionLayer> layers, HitlGate hitlGate,
                               Supplier<PermissionMode> modeSupplier) {
        this.layers = layers;
        this.hitlGate = hitlGate;
        this.modeSupplier = modeSupplier;
    }

    public static PermissionPipeline create(PermissionConfig config, Supplier<PermissionMode> modeSupplier,
                                            HitlGate hitlGate) {
        List<PermissionLayer> layers = List.of(
            new BlacklistLayer(),
            new SandboxLayer(),
            RuleEngineLayer.fromTiers(config.localRules(), config.projectRules(), config.userRules()));
        return new PermissionPipeline(layers, hitlGate, modeSupplier);
    }

    public synchronized void resetSessionApprovals() {
        sessionApprovals.revoke();
        sessionApprovals = new SessionApprovals();
    }

    public synchronized void revokeSessionApprovals() {
        sessionApprovals.revoke();
    }

    public PermissionEvaluator forSubAgent(PermissionMode mode, HitlGate gate) {
        // Background agents keep the scope of the conversation that created them.
        SessionApprovals approvals = sessionApprovals;
        Object agent = new Object();
        return (ctx, cancelFlag) -> evaluate(ctx, cancelFlag, mode, gate, agent, approvals);
    }

    @Override
    public PermissionOutcome evaluate(ToolCallContext ctx, AtomicBoolean cancelFlag) {
        SessionApprovals approvals = sessionApprovals;
        return evaluate(ctx, cancelFlag, modeSupplier.get(), hitlGate, null, approvals);
    }

    private PermissionOutcome evaluate(ToolCallContext ctx, AtomicBoolean cancelFlag, PermissionMode mode,
                                       HitlGate gate, Object agent, SessionApprovals approvals) {
        if (ctx.parseFailed()) {
            return PermissionOutcome.deny(new PermissionDecision.Deny(
                "PARSE", "工具参数解析失败", "请检查工具调用参数格式"));
        }

        var member = TeammateContext.get();
        if (member != null && !member.isLead() && ToolMetadata.AGENT_TOOLS.contains(ctx.registryName())
            && (!ToolFilter.TEAM_COLLAB_TOOLS.contains(ctx.registryName())
                || !member.teamName().equals(ctx.matchKey()))) {
            return PermissionOutcome.deny(new PermissionDecision.Deny(
                "TEAM_SCOPE", "队员只能使用本团队的协作工具", "请由负责人操作"));
        }
        for (PermissionLayer layer : layers) {
            var decision = layer.evaluate(ctx);
            if (decision.isPresent()) {
                return applyDecision(decision.get(), ctx, cancelFlag, mode, gate, agent, approvals);
            }
        }
        return applyDecision(ModeFallbackLayer.decisionFor(mode, ctx.category()),
            ctx, cancelFlag, mode, gate, agent, approvals);
    }

    private PermissionOutcome applyDecision(
        PermissionDecision decision, ToolCallContext ctx, AtomicBoolean cancelFlag, PermissionMode mode,
        HitlGate gate, Object agent, SessionApprovals approvals) {
        return switch (decision) {
            case PermissionDecision.Allow allow -> PermissionOutcome.allow();
            case PermissionDecision.Deny deny -> PermissionOutcome.deny(deny);
            case PermissionDecision.Ask ask -> approvals.resolve(ctx, ask, mode, agent, gate, cancelFlag);
        };
    }
}

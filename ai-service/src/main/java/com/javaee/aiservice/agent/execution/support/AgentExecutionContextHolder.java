package com.javaee.aiservice.agent.execution.support;

import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;

/**
 * Thread-bound execution and durable recovery scopes shared across Agent execution components.
 */
public final class AgentExecutionContextHolder {

    public record ProtocolRunScope(String traceId, String executionId) {
    }

    private static final ThreadLocal<ProtocolRunScope> PROTOCOL_SCOPE = new ThreadLocal<>();
    private static final ThreadLocal<AgentRecoveryScope> RECOVERY_SCOPE = new ThreadLocal<>();

    private AgentExecutionContextHolder() {
    }

    public static ProtocolRunScope getProtocolScope() {
        return PROTOCOL_SCOPE.get();
    }

    public static void setProtocolScope(ProtocolRunScope scope) {
        PROTOCOL_SCOPE.set(scope);
    }

    public static void restoreProtocolScope(ProtocolRunScope previous) {
        if (previous == null) {
            PROTOCOL_SCOPE.remove();
        } else {
            PROTOCOL_SCOPE.set(previous);
        }
    }

    public static AgentRecoveryScope getRecoveryScope() {
        return RECOVERY_SCOPE.get();
    }

    public static void setRecoveryScope(AgentRecoveryScope scope) {
        RECOVERY_SCOPE.set(scope);
    }

    public static void clearRecoveryScope() {
        RECOVERY_SCOPE.remove();
    }
}

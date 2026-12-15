package com.javaee.aiservice.agent.execution.dispatch.handler;

import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;

import java.util.Map;

/**
 * Immutable context passed into an {@link AgentToolHandler} during tool dispatch.
 */
public record ToolExecutionContext(
        AgentPlanStep step,
        AgentExecutionRequest request,
        Map<String, Object> context
) {
    public String toolName() {
        return step.getToolName();
    }

    public Map<String, Object> params() {
        return step.getParams();
    }
}

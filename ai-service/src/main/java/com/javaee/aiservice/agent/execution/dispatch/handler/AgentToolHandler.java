package com.javaee.aiservice.agent.execution.dispatch.handler;

import com.javaee.aiservice.agent.execution.model.AgentToolResult;

import java.util.Set;

/**
 * Strategy contract for domain-scoped Agent tool execution handlers.
 */
public interface AgentToolHandler {

    Set<String> supportedTools();

    default boolean supports(String toolName) {
        return toolName != null && supportedTools().contains(toolName);
    }

    AgentToolResult execute(ToolExecutionContext ctx);
}

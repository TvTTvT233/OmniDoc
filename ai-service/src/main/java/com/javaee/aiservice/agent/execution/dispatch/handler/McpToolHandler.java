package com.javaee.aiservice.agent.execution.dispatch.handler;

import com.javaee.aiservice.agent.execution.mcp.McpToolResultAdapter;
import com.javaee.aiservice.agent.execution.mcp.contract.McpErrorCode;
import com.javaee.aiservice.agent.execution.mcp.contract.McpToolCallResult;
import com.javaee.aiservice.agent.execution.mcp.contract.McpToolGateway;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.Set;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.OBJECT_MAPPER;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.hasNoInternetIntent;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isMcpToolName;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.mcpRemoteToolName;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.mcpServerId;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Handles dynamic MCP remote search/tool invocations ({@code mcp.*}) and pre-call routing validation.
 */
@Component
public class McpToolHandler implements AgentToolHandler {

    private final McpToolResultAdapter mcpToolResultAdapter = new McpToolResultAdapter(OBJECT_MAPPER);
    private final McpToolGateway mcpToolGateway;
    private final int mcpMaxResultChars;

    @Autowired
    public McpToolHandler(
            @Nullable McpToolGateway mcpToolGateway,
            @Value("${agent.mcp.servers.web-search.max-result-chars:30000}") int mcpMaxResultChars
    ) {
        this.mcpToolGateway = mcpToolGateway;
        this.mcpMaxResultChars = mcpMaxResultChars;
    }

    @Override
    public Set<String> supportedTools() {
        return Set.of();
    }

    @Override
    public boolean supports(String toolName) {
        return isMcpToolName(toolName);
    }

    public AgentToolResult validateMcpRouting(AgentPlanStep step, AgentExecutionRequest request) {
        if (!isMcpToolName(step.getToolName())) {
            return null;
        }
        if (hasNoInternetIntent(request.getTask())) {
            return mcpErrorResult(step, McpErrorCode.MCP_TOOL_NOT_ALLOWED,
                    "MCP search is blocked because the user explicitly disabled network access");
        }
        if (mcpToolGateway == null) {
            return mcpErrorResult(step, McpErrorCode.MCP_UNAVAILABLE,
                    "MCP search gateway is unavailable");
        }
        try {
            if (!mcpToolGateway.supports(step.getToolName())) {
                return mcpErrorResult(step, McpErrorCode.MCP_TOOL_NOT_ALLOWED,
                        "MCP tool is not available or allowed: " + step.getToolName());
            }
        } catch (Exception e) {
            return mcpErrorResult(step, McpErrorCode.MCP_UNAVAILABLE,
                    "MCP search gateway is unavailable: " + valueOrDefault(e.getMessage(), e.getClass().getSimpleName()));
        }
        return null;
    }

    @Override
    public AgentToolResult execute(ToolExecutionContext ctx) {
        AgentPlanStep step = ctx.step();
        try {
            McpToolCallResult callResult = mcpToolGateway.callTool(step.getToolName(), step.getParams());
            return mcpToolResultAdapter.adapt(callResult, step.getParams(), mcpMaxResultChars);
        } catch (Exception e) {
            return mcpErrorResult(step, McpErrorCode.MCP_UNAVAILABLE,
                    "MCP tool call failed: " + valueOrDefault(e.getMessage(), e.getClass().getSimpleName()));
        }
    }

    public AgentToolResult mcpErrorResult(AgentPlanStep step, McpErrorCode errorCode, String message) {
        McpToolCallResult failure = McpToolCallResult.failure(
                mcpServerId(step.getToolName()), mcpRemoteToolName(step.getToolName()),
                step.getToolName(), errorCode, message, 0L);
        return mcpToolResultAdapter.adapt(failure, step.getParams(), mcpMaxResultChars);
    }
}

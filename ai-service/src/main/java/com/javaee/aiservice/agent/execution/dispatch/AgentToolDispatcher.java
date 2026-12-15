package com.javaee.aiservice.agent.execution.dispatch;

import com.fasterxml.jackson.core.type.TypeReference;
import com.javaee.aiservice.agent.execution.approval.AgentApprovalCoordinator;
import com.javaee.aiservice.agent.execution.dispatch.handler.AgentToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.McpToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.ToolExecutionContext;
import com.javaee.aiservice.agent.execution.mcp.contract.McpErrorCode;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentStepStatus;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder.ProtocolRunScope;
import com.javaee.aiservice.agent.execution.task.AgentTaskRegistry;
import com.javaee.aiservice.agent.execution.tool.AgentToolDefinition;
import com.javaee.aiservice.agent.execution.tool.AgentToolParameterDefinition;
import com.javaee.aiservice.agent.execution.tool.AgentToolRegistry;
import com.javaee.aiservice.internal.InternalService;
import com.javaee.aiservice.memory.context.MemoryContextException;
import com.javaee.aiservice.taskrun.TaskRunMetadata;
import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;
import com.javaee.aiservice.taskrun.recovery.AgentRunStore;
import com.javaee.aiservice.taskrun.recovery.ToolReplayPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.OBJECT_MAPPER;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.asString;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isMcpToolName;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isValueMissing;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.mcpRemoteToolName;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.mcpServerId;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.safeJson;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.toStringObjectMap;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Central tool execution dispatcher: resolves step placeholders, validates schema constraints,
 * coordinates destructive approvals and durable operation ledger semantics, and dispatches to
 * auto-registered {@link AgentToolHandler} strategies.
 */
@Component
public class AgentToolDispatcher {

    private static final Logger log = LoggerFactory.getLogger(AgentToolDispatcher.class);
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\$\\{([^}]+)}");
    private static final Set<String> SAFE_CONTEXT_KEYS = Set.of(
            "answer", "sources", "retrieved", "results", "fileUrl", "objectName",
            "bucketName", "recycleId", "versionId", "documentId", "documentTitle",
            "documentContent", "documentVersion", "query", "frontendAction",
            "requiresFrontendWrite", "writeMode", "changeLog", "persisted", "insertAfterText"
    );

    private final AgentToolRegistry toolRegistry;
    private final Map<String, AgentToolHandler> handlerMap;
    private final List<AgentToolHandler> dynamicHandlers;
    private final McpToolHandler mcpToolHandler;
    private final AgentApprovalCoordinator approvalCoordinator;
    private final InternalService internalService;
    private final AgentTaskRegistry taskRegistry;
    private final AgentRunStore durableStore;

    @Autowired
    public AgentToolDispatcher(
            AgentToolRegistry toolRegistry,
            List<AgentToolHandler> handlers,
            McpToolHandler mcpToolHandler,
            AgentApprovalCoordinator approvalCoordinator,
            @Nullable InternalService internalService,
            @Nullable AgentTaskRegistry taskRegistry,
            @Nullable AgentRunStore durableStore
    ) {
        this(Objects.requireNonNull(toolRegistry, "toolRegistry must not be null"),
                toolRegistry, handlers, mcpToolHandler, approvalCoordinator, internalService, taskRegistry, durableStore);
    }

    public static AgentToolDispatcher forLegacyTest(
            @Nullable AgentToolRegistry toolRegistry,
            List<AgentToolHandler> handlers,
            McpToolHandler mcpToolHandler,
            AgentApprovalCoordinator approvalCoordinator,
            @Nullable InternalService internalService,
            @Nullable AgentTaskRegistry taskRegistry,
            @Nullable AgentRunStore durableStore
    ) {
        AgentToolRegistry validationRegistry = toolRegistry != null ? toolRegistry : new AgentToolRegistry();
        return new AgentToolDispatcher(toolRegistry, validationRegistry, handlers, mcpToolHandler,
                approvalCoordinator, internalService, taskRegistry, durableStore);
    }

    private AgentToolDispatcher(
            @Nullable AgentToolRegistry toolRegistry,
            AgentToolRegistry validationRegistry,
            List<AgentToolHandler> handlers,
            McpToolHandler mcpToolHandler,
            AgentApprovalCoordinator approvalCoordinator,
            @Nullable InternalService internalService,
            @Nullable AgentTaskRegistry taskRegistry,
            @Nullable AgentRunStore durableStore
    ) {
        this.toolRegistry = toolRegistry;
        this.mcpToolHandler = mcpToolHandler;
        this.approvalCoordinator = approvalCoordinator;
        this.internalService = internalService;
        this.taskRegistry = taskRegistry;
        this.durableStore = durableStore;

        Map<String, AgentToolHandler> registered = new LinkedHashMap<>();
        List<AgentToolHandler> prefixHandlers = new ArrayList<>();
        if (handlers != null) {
            for (AgentToolHandler handler : handlers) {
                Set<String> tools = handler.supportedTools();
                if (tools == null || tools.isEmpty()) {
                    prefixHandlers.add(handler);
                    continue;
                }
                for (String toolName : tools) {
                    AgentToolHandler existing = registered.put(toolName, handler);
                    if (existing != null && existing != handler) {
                        throw new IllegalStateException("Duplicate AgentToolHandler registered for tool: " + toolName);
                    }
                }
            }
        }
        this.handlerMap = Map.copyOf(registered);
        this.dynamicHandlers = List.copyOf(prefixHandlers);
        validateRegisteredTools(validationRegistry);
    }

    private void validateRegisteredTools(AgentToolRegistry registry) {
        for (AgentToolDefinition definition : registry.list()) {
            String toolName = definition.getName();
            if (!handlerMap.containsKey(toolName)
                    && dynamicHandlers.stream().noneMatch(handler -> handler.supports(toolName))) {
                throw new IllegalStateException("No AgentToolHandler registered for tool: " + toolName);
            }
        }
    }

    public AgentToolResult runStepWithRetry(AgentPlanStep step,
                                            AgentExecutionRequest request,
                                            Map<String, Object> context,
                                            int iteration,
                                            List<Map<String, Object>> timeline) {
        int maxAttempts = ToolReplayPolicy.replaySafe(step.getToolName())
                ? Math.max(1, Math.min(3, step.getMaxRetries() + 1))
                : 1;
        AgentToolResult lastResult = null;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            step.setAttempts(attempt);
            long stepStartedAt = System.currentTimeMillis();
            step.setStatus(AgentStepStatus.RUNNING.value());
            ProtocolRunScope scope = AgentExecutionContextHolder.getProtocolScope();
            String callId = scope == null || taskRegistry == null ? null : taskRegistry.beginTool(
                    scope.traceId(), scope.executionId(),
                    scope.executionId() + ":" + step.getId(), step.getToolName(), attempt);
            AgentToolResult result;
            try {
                result = executeStep(step, request, context);
            } catch (RuntimeException error) {
                if (scope != null && taskRegistry != null) {
                    taskRegistry.finishTool(scope.traceId(), callId, "error");
                }
                throw error;
            }
            decorateResult(result, step, stepStartedAt);
            step.setStatus(normalizeStatus(result, step));
            step.setObservation(result.getMessage());

            if (AgentStepStatus.SUCCESS.value().equals(result.getStatus()) && !isBlank(step.getSuccessCriteria())) {
                String unmet = evaluateSuccessCriteria(step, result);
                if (unmet != null) {
                    AgentToolResult downgraded = AgentToolResult.error(step.getToolName(), "未满足 successCriteria: " + unmet);
                    downgraded.setData(result.getData());
                    decorateResult(downgraded, step, stepStartedAt);
                    step.setStatus(AgentStepStatus.ERROR.value());
                    step.setObservation(downgraded.getMessage());
                    step.setThought("结果未达到 successCriteria，准备重试或 replan: " + unmet);
                    timeline.add(timelineEvent(iteration, step, downgraded));
                    lastResult = downgraded;
                    if (scope != null && taskRegistry != null) {
                        taskRegistry.finishTool(scope.traceId(), callId, "error");
                    }
                    if ("none".equalsIgnoreCase(step.getRetryPolicy()) || attempt >= maxAttempts) {
                        step.setLastError(downgraded.getMessage());
                        return downgraded;
                    }
                    step.setLastError(downgraded.getMessage());
                    sleepBackoff(step.getRetryPolicy(), attempt);
                    continue;
                }
            }

            step.setThought(buildThought(step, result, attempt, maxAttempts));
            timeline.add(timelineEvent(iteration, step, result));
            lastResult = result;
            if (scope != null && taskRegistry != null) {
                taskRegistry.finishTool(scope.traceId(), callId, result.getStatus());
            }

            if (!"error".equals(result.getStatus()) || result.isRequiresAction()) {
                return result;
            }
            if (!isRetryableToolError(result) || "none".equalsIgnoreCase(step.getRetryPolicy()) || attempt >= maxAttempts) {
                step.setLastError(result.getMessage());
                return result;
            }
            step.setLastError(result.getMessage());
            sleepBackoff(step.getRetryPolicy(), attempt);
        }
        return lastResult;
    }

    public AgentToolResult executeStep(AgentPlanStep step,
                                       AgentExecutionRequest request,
                                       Map<String, Object> context) {
        return executeStep(step, request, context, null);
    }

    public AgentToolResult executeStep(AgentPlanStep step,
                                       AgentExecutionRequest request,
                                       Map<String, Object> context,
                                       Map<String, Object> approvalParams) {
        try {
            resolvePlaceholders(step, request, context);
            AgentToolResult mcpRoutingResult = mcpToolHandler.validateMcpRouting(step, request);
            if (mcpRoutingResult != null) {
                return mcpRoutingResult;
            }
            AgentToolResult validationResult = validateToolParameters(step);
            if (validationResult != null) {
                return validationResult;
            }
            AgentToolResult approvalResult = approvalCoordinator.enforceDestructiveApproval(step, context, approvalParams);
            if (approvalResult != null) {
                return approvalResult;
            }
            if (!internalService.hasPermission(step.getToolName(), context)) {
                return AgentToolResult.error(step.getToolName(), "没有执行此工具的权限或缺少服务端确认");
            }
            AgentRecoveryScope scope = AgentExecutionContextHolder.getRecoveryScope();
            if (scope == null) {
                return withFrontendAction(dispatchTool(step, request, context), step, context, asString(context.get("traceId")));
            }
            scope.assertLive();
            if (("document-read".equals(step.getToolName())
                    || "file-delete".equals(step.getToolName()) && !isBlank(asString(step.getParams().get("documentId"))))
                    && !(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes)) {
                return AgentToolResult.actionRequired(step.getToolName(), "此步骤需要当前登录授权，请在页面继续任务。",
                        Map.of("recoveryReason", "AUTHORIZATION_REQUIRED"));
            }
            boolean safe = ToolReplayPolicy.replaySafe(step.getToolName());
            AgentRunStore.Operation op = durableStore.beginOperation(scope.lease, step.getId(), step.getToolName(), step.getParams(), safe);
            if ("REUSE".equals(op.decision())) {
                return OBJECT_MAPPER.convertValue(op.result(), AgentToolResult.class);
            }
            if (!"EXECUTE".equals(op.decision())) {
                return AgentToolResult.actionRequired(step.getToolName(),
                        "操作结果尚未确定或已达到重试上限，请核对后再处理。", Map.of("recoveryReason", op.decision()));
            }
            AgentToolResult result;
            try {
                result = dispatchTool(step, request, context);
            } catch (Exception e) {
                if (safe) {
                    throw e;
                }
                result = AgentToolResult.error(step.getToolName(), "远程写操作结果无法确定");
            }
            result = withFrontendAction(result, step, context, scope.run.id());
            durableStore.completeOperation(scope.lease, step.getId(),
                    OBJECT_MAPPER.convertValue(result, new TypeReference<>() {}),
                    "success".equals(result.getStatus()), safe);
            if (!safe && !"success".equals(result.getStatus())) {
                return AgentToolResult.actionRequired(step.getToolName(),
                        "写操作可能已执行，已停止自动重试，请核对目标。", Map.of("recoveryReason", "OUTCOME_UNKNOWN"));
            }
            return result;
        } catch (AgentRunStore.BudgetExceeded | MemoryContextException | ResponseStatusException | DataAccessException e) {
            throw e;
        } catch (Exception e) {
            log.error("工具执行失败");
            return AgentToolResult.error(step.getToolName(), e.getMessage());
        }
    }

    public AgentToolResult executeDirect(String toolName,
                                         Map<String, Object> params,
                                         AgentExecutionRequest request,
                                         Map<String, Object> context) {
        Map<String, Object> mutableParams = params == null ? new HashMap<>() : new HashMap<>(params);
        AgentPlanStep step = new AgentPlanStep("direct", toolName, toolName, mutableParams);
        return dispatchTool(step, request, context);
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> retryHistoricalStep(String traceId,
                                                   String stepId,
                                                   Map<String, Object> overrideParams,
                                                   String authenticatedUserId) {
        Map<String, Object> snapshot = taskRegistry.get(traceId);
        if (snapshot == null || snapshot.isEmpty()) {
            return Map.of("status", "not_found", "traceId", traceId);
        }
        approvalCoordinator.assertSnapshotAndConversationOwner(snapshot, authenticatedUserId, "无权重试该任务");
        if (!Set.of("success", "error", "cancelled").contains(asString(snapshot.get("status")))) {
            return Map.of("status", "not_terminal", "traceId", traceId);
        }
        Object planObj = snapshot.get("plan");
        if (!(planObj instanceof List<?> planList)) {
            return Map.of("status", "no_plan", "traceId", traceId);
        }
        AgentPlanStep target = null;
        for (Object item : planList) {
            if (item instanceof AgentPlanStep s && stepId.equals(s.getId())) {
                target = s;
                break;
            }
        }
        if (target == null) {
            return Map.of("status", "step_not_found", "traceId", traceId, "stepId", stepId);
        }
        if (overrideParams != null && !overrideParams.isEmpty()) {
            target.getParams().putAll(overrideParams);
        }
        AgentExecutionRequest request = new AgentExecutionRequest();
        request.setTask(asString(snapshot.get("task")));
        request.setUserId(asString(snapshot.get("userId")));
        request.setConversationId(asString(snapshot.get("conversationId")));
        Map<String, Object> ctx = snapshot.get("context") instanceof Map<?, ?> raw
                ? new HashMap<>((Map<String, Object>) raw)
                : new HashMap<>();
        long started = System.currentTimeMillis();
        target.setStatus(AgentStepStatus.RUNNING.value());
        String retryCallId = taskRegistry.beginTool(traceId, UUID.randomUUID().toString(),
                "retry:" + stepId, target.getToolName(), target.getAttempts() + 1);
        AgentToolResult result;
        try {
            result = executeStep(target, request, ctx);
            taskRegistry.finishTool(traceId, retryCallId, result.getStatus());
        } catch (RuntimeException error) {
            taskRegistry.finishTool(traceId, retryCallId, "error");
            throw error;
        }
        decorateResult(result, target, started);
        target.setStatus(normalizeStatus(result, target));
        target.setObservation(result.getMessage());
        target.setAttempts(target.getAttempts() + 1);

        Map<String, Object> retryInfo = new LinkedHashMap<>();
        retryInfo.put("stepId", stepId);
        retryInfo.put("status", result.getStatus());
        retryInfo.put("observation", result.getMessage());
        retryInfo.put("data", result.getData());
        retryInfo.put("attempts", target.getAttempts());
        retryInfo.put("retriedAt", System.currentTimeMillis());
        snapshot.put("singleStepRetry", retryInfo);
        snapshot.put(TaskRunMetadata.KEY, taskRegistry.get(traceId).get(TaskRunMetadata.KEY));
        taskRegistry.save(traceId, snapshot);

        Map<String, Object> response = new LinkedHashMap<>(retryInfo);
        response.put("traceId", traceId);
        return response;
    }

    public AgentToolResult dispatchTool(AgentPlanStep step,
                                        AgentExecutionRequest request,
                                        Map<String, Object> context) {
        String tool = step.getToolName();
        AgentToolHandler handler = handlerMap.get(tool);
        if (handler == null) {
            for (AgentToolHandler candidate : dynamicHandlers) {
                if (candidate.supports(tool)) {
                    handler = candidate;
                    break;
                }
            }
        }
        if (handler == null) {
            return AgentToolResult.error(tool, "未知工具: " + tool);
        }
        return handler.execute(new ToolExecutionContext(step, request, context));
    }

    public void resolvePlaceholders(AgentPlanStep step,
                                    AgentExecutionRequest request,
                                    Map<String, Object> context) {
        Map<String, Object> params = step.getParams();
        if (params == null || params.isEmpty()) {
            return;
        }
        for (Map.Entry<String, Object> entry : new ArrayList<>(params.entrySet())) {
            Object value = entry.getValue();
            if (value instanceof String text && text.contains("${")) {
                String resolved = renderTemplate(text, request, context);
                params.put(entry.getKey(), resolved);
            }
        }
    }

    public AgentToolResult validateToolParameters(AgentPlanStep step) {
        AgentToolDefinition definition = toolRegistry == null ? null : toolRegistry.get(step.getToolName());
        if (definition == null) {
            return null;
        }

        Map<String, Object> params = step.getParams();
        if ("file-delete".equals(definition.getName())
                && isValueMissing(params.get("documentId"))
                && isValueMissing(params.get("objectName"))) {
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("toolName", definition.getName());
            data.put("missingParameters", List.of("documentId/objectName"));
            data.put("parameterSchema", definition.getParameterSchema());
            data.put("question", "工具 file-delete 需要提供前端documentId或MinIO对象名称objectName");
            data.put("nextStep", "请从前端上下文传入 documentId，或直接提供 bucketName/objectName 后重试。");
            data.put("interactionType", "user_input");
            data.put("resumeMode", "continue_trace");
            data.put("resumeEndpointTemplate", "/api/ai/agent/tasks/{traceId}/continue");
            return AgentToolResult.actionRequired(definition.getName(),
                    "请提供前端documentId或MinIO对象名称objectName", data);
        }
        List<String> missing = new ArrayList<>();
        Map<String, String> invalid = new LinkedHashMap<>();
        for (AgentToolParameterDefinition parameter : definition.getParameterSchema().values()) {
            Object value = params.get(parameter.getName());
            if (parameter.isRequired() && isValueMissing(value)) {
                missing.add(parameter.getName());
                continue;
            }
            if (isValueMissing(value)) {
                continue;
            }
            if (!isTypeCompatible(value, parameter.getType())) {
                invalid.put(parameter.getName(), "期望类型: " + parameter.getType());
                continue;
            }
            if (parameter.getAllowedValues() != null && !parameter.getAllowedValues().isEmpty()
                    && !parameter.getAllowedValues().contains(value)
                    && !parameter.getAllowedValues().contains(value.toString())) {
                invalid.put(parameter.getName(), "仅允许: " + parameter.getAllowedValues());
                continue;
            }
            if ("integer".equals(parameter.getType())) {
                long numeric;
                try {
                    numeric = Long.parseLong(value.toString());
                } catch (NumberFormatException ignore) {
                    invalid.put(parameter.getName(), "期望类型: integer");
                    continue;
                }
                if (parameter.getMinValue() != null && numeric < parameter.getMinValue().longValue()) {
                    invalid.put(parameter.getName(), "最小值: " + parameter.getMinValue());
                    continue;
                }
                if (parameter.getMaxValue() != null && numeric > parameter.getMaxValue().longValue()) {
                    invalid.put(parameter.getName(), "最大值: " + parameter.getMaxValue());
                    continue;
                }
            }
            if (parameter.getPattern() != null && !value.toString().matches(parameter.getPattern())) {
                invalid.put(parameter.getName(), "格式不匹配: " + parameter.getPattern());
            }
        }

        if (missing.isEmpty() && invalid.isEmpty()) {
            return null;
        }

        StringBuilder question = new StringBuilder("工具 ").append(definition.getName()).append(" 缺少必要信息: ");
        if (!missing.isEmpty()) {
            question.append("缺失参数 ").append(missing);
        }
        if (!invalid.isEmpty()) {
            if (!missing.isEmpty()) {
                question.append("; ");
            }
            question.append("非法参数 ").append(invalid.keySet());
        }

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("toolName", definition.getName());
        data.put("missingParameters", missing);
        data.put("invalidParameters", invalid);
        data.put("parameterSchema", definition.getParameterSchema());
        data.put("question", question.toString());
        data.put("nextStep", "请补齐缺失或类型不正确的参数后，将参数放入 context 或工具 params 中重试。");
        data.put("interactionType", "user_input");
        data.put("resumeMode", "continue_trace");
        data.put("resumeEndpointTemplate", "/api/ai/agent/tasks/{traceId}/continue");
        return AgentToolResult.actionRequired(definition.getName(), question.toString(), data);
    }

    public String evaluateSuccessCriteria(AgentPlanStep step, AgentToolResult result) {
        String criteria = step.getSuccessCriteria();
        if (isBlank(criteria)) {
            return null;
        }
        String observation = valueOrDefault(result.getMessage(), "");
        Map<String, Object> data = result.getData() == null ? Map.of() : result.getData();
        for (String raw : criteria.split("[;；]")) {
            String token = raw.trim();
            if (token.isEmpty()) {
                continue;
            }
            if (token.startsWith("contains:")) {
                String keyword = token.substring("contains:".length()).trim();
                if (!observation.contains(keyword) && !safeJson(data).contains(keyword)) {
                    return token;
                }
            } else if (token.startsWith("data.")) {
                String expr = token.substring("data.".length());
                String key;
                String expected = null;
                int eq = expr.indexOf('=');
                if (eq > 0) {
                    key = expr.substring(0, eq).trim();
                    expected = expr.substring(eq + 1).trim();
                } else {
                    key = expr.trim();
                }
                Object actual = data.get(key);
                if (actual == null || actual.toString().isBlank()) {
                    return token;
                }
                if (expected != null && !expected.equals(actual.toString())) {
                    return token;
                }
            }
        }
        return null;
    }

    public void decorateResult(AgentToolResult result, AgentPlanStep step, long startedAt) {
        long finishedAt = System.currentTimeMillis();
        result.setStepId(step.getId());
        result.setStartedAt(startedAt);
        result.setFinishedAt(finishedAt);
        result.setDurationMs(Math.max(0, finishedAt - startedAt));
    }

    public String normalizeStatus(AgentToolResult result, AgentPlanStep step) {
        if (result.isRequiresAction()) {
            return "ask-user".equals(step.getToolName())
                    ? AgentStepStatus.WAITING_USER.value()
                    : AgentStepStatus.WAITING_USER.value();
        }
        return result.getStatus();
    }

    public Map<String, Object> timelineEvent(int iteration, AgentPlanStep step, AgentToolResult result) {
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("iteration", iteration);
        event.put("stepId", step.getId());
        event.put("description", step.getDescription());
        event.put("toolName", step.getToolName());
        event.put("status", step.getStatus());
        event.put("observation", step.getObservation());
        if (result != null) {
            event.put("durationMs", result.getDurationMs());
            event.put("resultSummary", result.getMessage());
            Object mcpMetadata = result.getData().get("mcp");
            if (mcpMetadata instanceof Map<?, ?> rawMcp) {
                Map<String, Object> mcpTrace = toStringObjectMap(rawMcp);
                mcpTrace.put("status", result.getStatus());
                event.put("mcp", mcpTrace);
            } else if (isMcpToolName(step.getToolName())) {
                Map<String, Object> mcpTrace = new LinkedHashMap<>();
                mcpTrace.put("serverId", mcpServerId(step.getToolName()));
                mcpTrace.put("remoteToolName", mcpRemoteToolName(step.getToolName()));
                mcpTrace.put("exposedToolName", step.getToolName());
                mcpTrace.put("status", result.getStatus());
                mcpTrace.put("durationMs", result.getDurationMs());
                event.put("mcp", mcpTrace);
            }
        }
        return event;
    }

    @SuppressWarnings("unchecked")
    public void mergeToolResultIntoContext(Map<String, Object> context, AgentToolResult result, AgentPlanStep step) {
        context.put("lastTool", result.getToolName());
        context.put("lastToolStatus", result.getStatus());
        context.put("lastObservation", result.getMessage());
        if ("success".equals(result.getStatus())) {
            for (Map.Entry<String, Object> entry : result.getData().entrySet()) {
                if (entry.getValue() != null && SAFE_CONTEXT_KEYS.contains(entry.getKey())) {
                    context.put(entry.getKey(), entry.getValue());
                }
            }
        }
        if (step != null && step.getId() != null) {
            Object existing = context.get("__stepResults__");
            Map<String, Object> stepResults = existing instanceof Map
                    ? (Map<String, Object>) existing
                    : new LinkedHashMap<>();
            Map<String, Object> snapshot = new LinkedHashMap<>();
            snapshot.put("status", result.getStatus());
            snapshot.put("observation", result.getMessage());
            snapshot.put("data", result.getData());
            stepResults.put(step.getId(), snapshot);
            String shortId = step.getId().contains("-")
                    ? step.getId().substring(step.getId().lastIndexOf('-') + 1)
                    : step.getId();
            stepResults.putIfAbsent(shortId, snapshot);
            context.put("__stepResults__", stepResults);
        }
    }

    public void removePreviousActionRequiredResult(List<AgentToolResult> toolResults, AgentPlanStep step) {
        if (!AgentStepStatus.WAITING_USER.value().equals(step.getStatus())) {
            return;
        }
        String stepId = step.getId();
        toolResults.removeIf(result -> stepId != null && stepId.equals(result.getStepId()) && result.isRequiresAction());
    }

    private AgentToolResult withFrontendAction(AgentToolResult result,
                                               AgentPlanStep step,
                                               Map<String, Object> context,
                                               String traceId) {
        if (Boolean.TRUE.equals(result.getData().get("requiresFrontendWrite"))) {
            Map<String, Object> data = new LinkedHashMap<>(result.getData());
            data.put("actionId", traceId + ":" + step.getId());
            data.put("expectedVersion", context.getOrDefault("documentVersion", ""));
            result.setData(data);
        }
        return result;
    }

    private String renderTemplate(String text, AgentExecutionRequest request, Map<String, Object> context) {
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text);
        StringBuilder buffer = new StringBuilder();
        while (matcher.find()) {
            String expression = matcher.group(1).trim();
            Object resolved = resolveExpression(expression, request, context);
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(
                    resolved == null ? "" : resolved.toString()));
        }
        matcher.appendTail(buffer);
        return buffer.toString();
    }

    @SuppressWarnings("unchecked")
    private Object resolveExpression(String expression, AgentExecutionRequest request, Map<String, Object> context) {
        if ("task".equals(expression)) {
            return request.getTask();
        }
        String[] parts = expression.split("\\.");
        if (parts.length < 2) {
            return context.get(expression);
        }
        String root = parts[0];
        if ("context".equals(root)) {
            return drillInto(context, parts, 1);
        }
        if ("steps".equals(root)) {
            Object steps = context.get("__stepResults__");
            if (!(steps instanceof Map)) {
                return null;
            }
            String stepId = parts[1];
            Object stepData = ((Map<String, Object>) steps).get(stepId);
            if (parts.length == 2) {
                return stepData;
            }
            if (stepData instanceof Map<?, ?> map) {
                return drillInto((Map<String, Object>) map, parts, 2);
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private Object drillInto(Map<String, Object> source, String[] parts, int from) {
        Object current = source;
        for (int i = from; i < parts.length; i++) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = ((Map<String, Object>) map).get(parts[i]);
        }
        return current;
    }

    private boolean isTypeCompatible(Object value, String type) {
        if (value == null) {
            return false;
        }
        return switch (valueOrDefault(type, "string")) {
            case "integer" -> value instanceof Number || value.toString().matches("^-?\\d+$");
            case "boolean" -> value instanceof Boolean
                    || "true".equalsIgnoreCase(value.toString())
                    || "false".equalsIgnoreCase(value.toString());
            default -> true;
        };
    }

    private boolean isRetryableToolError(AgentToolResult result) {
        if (!isMcpToolName(result.getToolName())) {
            return true;
        }
        String code = asString(result.getData().get("errorCode"));
        if (isBlank(code) && result.getData().get("mcp") instanceof Map<?, ?> rawMcp) {
            code = asString(rawMcp.get("errorCode"));
        }
        if (isBlank(code)) {
            return false;
        }
        return Set.of(
                McpErrorCode.MCP_UNAVAILABLE.name(),
                McpErrorCode.MCP_TIMEOUT.name(),
                McpErrorCode.MCP_TOOL_NOT_FOUND.name(),
                McpErrorCode.MCP_TOOL_ERROR.name()
        ).contains(code);
    }

    private String buildThought(AgentPlanStep step, AgentToolResult result, int attempt, int maxAttempts) {
        if (result.isRequiresAction()) {
            return "等待用户补充信息或确认: " + result.getMessage();
        }
        if (AgentStepStatus.SUCCESS.value().equals(result.getStatus())) {
            return "步骤 " + step.getId() + " 成功，可以继续后续依赖步骤。";
        }
        if (AgentStepStatus.ERROR.value().equals(result.getStatus())) {
            if (attempt < maxAttempts && !"none".equalsIgnoreCase(step.getRetryPolicy())) {
                return "步骤失败，将按 " + step.getRetryPolicy() + " 策略进行第 " + (attempt + 1) + " 次重试。";
            }
            return "步骤失败且已无重试余量，建议触发 replan 或返回错误。";
        }
        return "步骤进行中，等待结果。";
    }

    private void sleepBackoff(String policy, int attempt) {
        try {
            long base = "exponential".equalsIgnoreCase(policy) ? 200L * (1L << Math.min(attempt - 1, 4)) : 200L;
            Thread.sleep(Math.min(base, 2000L));
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }
}

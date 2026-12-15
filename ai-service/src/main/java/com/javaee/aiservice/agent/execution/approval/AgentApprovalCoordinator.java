package com.javaee.aiservice.agent.execution.approval;

import com.javaee.aiservice.agent.execution.event.AgentProgressBroadcaster;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder;
import com.javaee.aiservice.agent.execution.task.AgentTaskRegistry;
import com.javaee.aiservice.agent.execution.tool.AgentToolDefinition;
import com.javaee.aiservice.agent.execution.tool.AgentToolRegistry;
import com.javaee.aiservice.conversation.ConversationManager;
import com.javaee.aiservice.taskrun.TaskRunMetadata;
import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;
import com.javaee.aiservice.taskrun.recovery.AgentRunStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.asString;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.findStep;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.firstNonBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isValueMissing;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.publishTaskEvent;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.toPlanStep;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Coordinates server-side destructive tool approvals, target-binding verification,
 * continuation parameter refresh, and pending interaction payload assembly.
 */
@Component
public class AgentApprovalCoordinator {

    public record SnapshotApprovalDecision(Map<String, Object> immediateResult, AgentExecutionRequest resumedRequest) {
    }

    private final AgentToolRegistry toolRegistry;
    private final AgentApprovalService agentApprovalService;
    private final AgentTaskRegistry taskRegistry;
    private final ConversationManager conversationManager;
    private final AgentProgressBroadcaster progressBroadcaster;
    private final AgentRunStore durableStore;

    @Autowired
    public AgentApprovalCoordinator(
            @Nullable AgentToolRegistry toolRegistry,
            @Nullable AgentApprovalService agentApprovalService,
            @Nullable AgentTaskRegistry taskRegistry,
            @Nullable ConversationManager conversationManager,
            @Nullable AgentProgressBroadcaster progressBroadcaster,
            @Nullable AgentRunStore durableStore
    ) {
        this.toolRegistry = toolRegistry;
        this.agentApprovalService = agentApprovalService;
        this.taskRegistry = taskRegistry;
        this.conversationManager = conversationManager;
        this.progressBroadcaster = progressBroadcaster;
        this.durableStore = durableStore;
    }

    public AgentToolResult enforceDestructiveApproval(AgentPlanStep step,
                                                      Map<String, Object> context,
                                                      Map<String, Object> approvalParams) {
        AgentToolDefinition definition = toolRegistry == null ? null : toolRegistry.get(step.getToolName());
        if (definition == null || !definition.isDestructive()) {
            context.remove("confirmedAction");
            return null;
        }

        String userId = String.valueOf(context.get("userId"));
        step.setRequiresApproval(true);
        step.setRiskLevel("high");
        AgentRecoveryScope scope = AgentExecutionContextHolder.getRecoveryScope();
        if (scope != null) {
            if (durableStore.approved(scope.lease, step.getId(), step.getToolName(), step.getParams())) {
                context.put("confirmedAction", true);
                step.getParams().put("requireConfirmation", false);
                return null;
            }
            AgentRunStore.Challenge challenge = durableStore.challenge(scope.lease, step.getId(), step.getToolName(), step.getParams());
            return AgentToolResult.actionRequired(step.getToolName(), "危险操作需要确认当前目标和参数。",
                    Map.of("agentApprovalToken", challenge.token(), "expiresAt", challenge.expiresAt(), "params", step.getParams(),
                            "interactionType", "approval", "recoveryReason", "APPROVAL_REQUIRED"));
        }
        String token = asString(step.getParams().get("agentApprovalToken"));
        Map<String, Object> paramsForApproval = new LinkedHashMap<>(approvalParams == null ? step.getParams() : approvalParams);
        paramsForApproval.put("_approvalRunId", context.getOrDefault("traceId", ""));
        paramsForApproval.put("_approvalStepId", valueOrDefault(step.getId(), ""));
        AgentApprovalService.ApprovalResult result = agentApprovalService.verifyAndConsumeDetailed(token, userId, step.getToolName(), paramsForApproval);
        if (result == AgentApprovalService.ApprovalResult.OK) {
            context.put("confirmedAction", true);
            step.getParams().put("requireConfirmation", false);
            return null;
        }

        AgentApprovalService.ApprovalChallenge challenge =
                agentApprovalService.createChallenge(userId, step.getToolName(), paramsForApproval);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("agentApprovalToken", challenge.token());
        data.put("expiresAt", challenge.expiresAt());
        data.put("toolName", step.getToolName());
        data.put("params", step.getParams());
        data.put("approvalReason", result.name());
        data.put("nextStep", "确认危险操作后，将 agentApprovalToken 原样带回本接口重试。");
        data.put("interactionType", "approval");
        data.put("resumeMode", "approval_token");
        data.put("resumeEndpoint", "/api/ai/agent/approvals/confirm");
        String message = switch (result) {
            case MISSING -> "危险操作需要服务端二次确认";
            case EXPIRED_OR_USED -> "审批令牌已过期或已使用，请重新确认";
            case PARAMS_MISMATCH -> "审批令牌与当前参数不匹配，请重新确认";
            default -> "危险操作需要服务端二次确认";
        };
        return AgentToolResult.actionRequired(step.getToolName(), message, data);
    }

    public AgentRunStore.Run confirmDurableApproval(String userId, AgentExecutionRequest request) {
        String token = approvalTokenFrom(request);
        var pendingRun = durableStore.findApproval(userId, token)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "APPROVAL_NOT_FOUND"));
        List<AgentPlanStep> steps = pendingRun.checkpoint().get("plan") instanceof List<?> list
                ? list.stream().map(com.javaee.aiservice.agent.execution.support.AgentValueUtils::toPlanStep).filter(Objects::nonNull).toList()
                : List.of();
        for (AgentPlanStep step : steps) {
            for (String key : approvalContextOverrideKeys(step.getToolName())) {
                if (request.getContext().containsKey(key)
                        && !Objects.equals(String.valueOf(request.getContext().get(key)), String.valueOf(step.getParams().get(key)))) {
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "APPROVAL_PARAMS_CHANGED");
                }
            }
        }
        return durableStore.decide(userId, token, true);
    }

    @SuppressWarnings("unchecked")
    public SnapshotApprovalDecision prepareSnapshotApprovalConfirmation(String userId, AgentExecutionRequest request) {
        String token = approvalTokenFrom(request);
        Map<String, Object> snapshot = taskRegistry.findByApprovalToken(token);
        if (snapshot.isEmpty()) {
            return new SnapshotApprovalDecision(
                    Map.of("status", "not_found", "message", "未找到待确认任务或审批已失效"),
                    null);
        }
        assertSnapshotAndConversationOwner(snapshot, userId, "无权确认该任务");

        Map<String, Object> pending = snapshot.get("pendingApproval") instanceof Map<?, ?> raw
                ? new LinkedHashMap<>((Map<String, Object>) raw)
                : new LinkedHashMap<>();

        AgentExecutionRequest resumed = new AgentExecutionRequest();
        resumed.setTask(asString(snapshot.get("task")));
        resumed.setConversationId(asString(snapshot.get("conversationId")));
        resumed.setModel(request == null ? null : request.getModel());
        resumed.setContinueTraceId(asString(snapshot.get("traceId")));
        resumed.setApprovalToken(token);
        resumed.setReflectionEnabled(request == null ? null : request.getReflectionEnabled());
        resumed.setAutoReplan(request == null ? null : request.getAutoReplan());
        resumed.setMaxIterations(request == null ? null : request.getMaxIterations());
        resumed.setMaxToolCalls(request == null ? null : request.getMaxToolCalls());
        resumed.setReturnIntermediateSteps(request == null ? null : request.getReturnIntermediateSteps());
        Map<String, Object> resumedContext = snapshot.get("context") instanceof Map<?, ?> raw
                ? new HashMap<>((Map<String, Object>) raw)
                : new HashMap<>();
        resumedContext.put("agentApprovalToken", token);
        resumedContext.put("approvalToken", token);
        resumedContext.put("userId", userId);
        mergeLatestApprovalContext(resumedContext, request);
        resumed.setContext(resumedContext);
        if (pending.isEmpty()) {
            return new SnapshotApprovalDecision(
                    Map.of("status", "not_found", "message", "未找到待确认步骤", "traceId", snapshot.get("traceId")),
                    null);
        }
        return new SnapshotApprovalDecision(null, resumed);
    }

    public boolean cancelApproval(String authenticatedUserId, String token) {
        if (durableStore != null) {
            durableStore.decide(authenticatedUserId, token, false);
            return true;
        }
        Map<String, Object> snapshot = taskRegistry.findByApprovalToken(token);
        if (snapshot.isEmpty()) {
            return false;
        }
        assertSnapshotAndConversationOwner(snapshot, authenticatedUserId, "无权取消该任务");
        boolean removed = agentApprovalService.cancel(token);
        if (!removed) {
            return false;
        }
        snapshot.put("status", "cancelled");
        snapshot.put("stoppedReason", "approval_cancelled");
        snapshot.put("pendingApproval", null);
        snapshot.put("cancelledAt", System.currentTimeMillis());
        taskRegistry.save(asString(snapshot.get("traceId")), snapshot);
        Map<String, Object> runMetadata = TaskRunMetadata.map(snapshot.get(TaskRunMetadata.KEY));
        taskRegistry.finishRun(asString(snapshot.get("traceId")),
                TaskRunMetadata.text(runMetadata.get("executionId")), "cancelled");
        publishTaskEvent(progressBroadcaster, "task_cancelled", asString(snapshot.get("traceId")),
                authenticatedUserId, "cancelled", 100, "用户已否定高危操作，Agent 任务取消", snapshot);
        return true;
    }

    public void assertSnapshotAndConversationOwner(Map<String, Object> snapshot, String userId, String message) {
        String owner = asString(snapshot.get("userId"));
        String conversationId = asString(snapshot.get("conversationId"));
        if (!valueOrDefault(owner, "").equals(userId) || isBlank(conversationId)) {
            throw new SecurityException(message);
        }
        conversationManager.assertOwner(conversationId, userId);
    }

    public Map<String, Object> pendingApprovalFrom(List<AgentPlanStep> plan, List<AgentToolResult> toolResults) {
        if (toolResults == null || toolResults.isEmpty()) {
            return Map.of();
        }
        AgentToolResult last = toolResults.get(toolResults.size() - 1);
        if (!last.isRequiresAction() || last.getData() == null || !last.getData().containsKey("agentApprovalToken")) {
            return Map.of();
        }
        AgentPlanStep step = findStep(plan, last.getStepId());
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("agentApprovalToken", last.getData().get("agentApprovalToken"));
        pending.put("expiresAt", last.getData().get("expiresAt"));
        pending.put("stepId", last.getStepId());
        pending.put("toolName", last.getToolName());
        pending.put("params", step == null ? last.getData().get("params") : step.getParams());
        pending.put("message", last.getMessage());
        pending.put("createdAt", System.currentTimeMillis());
        return pending;
    }

    public Map<String, Object> pendingUserInputFrom(List<AgentPlanStep> plan,
                                                    List<AgentToolResult> toolResults,
                                                    String traceId) {
        if (toolResults == null || toolResults.isEmpty()) {
            return Map.of();
        }
        AgentToolResult last = toolResults.get(toolResults.size() - 1);
        if (!last.isRequiresAction() || last.getData() == null || last.getData().containsKey("agentApprovalToken")) {
            return Map.of();
        }
        AgentPlanStep step = findStep(plan, last.getStepId());
        Map<String, Object> pending = new LinkedHashMap<>();
        pending.put("interactionType", valueOrDefault(asString(last.getData().get("interactionType")), "user_input"));
        pending.put("resumeMode", "continue_trace");
        pending.put("traceId", traceId);
        pending.put("stepId", last.getStepId());
        pending.put("toolName", last.getToolName());
        pending.put("question", firstNonBlank(asString(last.getData().get("question")), last.getMessage()));
        pending.put("missingParameters", last.getData().getOrDefault("missingParameters", List.of()));
        pending.put("invalidParameters", last.getData().getOrDefault("invalidParameters", Map.of()));
        pending.put("missingFields", last.getData().getOrDefault("missingFields", List.of()));
        pending.put("options", last.getData().getOrDefault("options", List.of()));
        pending.put("params", step == null ? Map.of() : step.getParams());
        pending.put("resumeEndpoint", "/api/ai/agent/tasks/" + traceId + "/continue");
        pending.put("createdAt", System.currentTimeMillis());
        return pending;
    }

    public String approvalTokenFrom(AgentExecutionRequest request) {
        if (request == null) {
            return null;
        }
        String directToken = asString(request.getApprovalToken());
        if (!isBlank(directToken)) {
            return directToken;
        }
        if (request.getContext() == null) {
            return null;
        }
        return firstNonBlank(
                asString(request.getContext().get("agentApprovalToken")),
                asString(request.getContext().get("approvalToken"))
        );
    }

    public void refreshStepParamsFromContext(AgentPlanStep step, Map<String, Object> context) {
        if (step == null || context == null || context.isEmpty()) {
            return;
        }
        Map<String, Object> params = step.getParams();
        for (String key : approvalContextOverrideKeys(step.getToolName())) {
            Object value = context.get(key);
            if (!isValueMissing(value)) {
                params.put(key, value);
            }
        }
    }

    public Set<String> approvalContextOverrideKeys(String toolName) {
        return switch (valueOrDefault(toolName, "")) {
            case "file-download-url", "file-version-list" -> Set.of("objectName", "bucketName");
            case "file-delete" -> Set.of("objectName", "bucketName", "documentId");
            case "file-version-switch" -> Set.of("objectName", "bucketName", "targetVersionId");
            case "file-restore" -> Set.of("recycleId", "bucketName", "newObjectName");
            default -> Set.of();
        };
    }

    private void mergeLatestApprovalContext(Map<String, Object> targetContext, AgentExecutionRequest request) {
        if (request == null || request.getContext() == null || request.getContext().isEmpty()) {
            return;
        }
        targetContext.putAll(request.getContext());
    }
}

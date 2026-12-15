package com.javaee.aiservice.agent.execution.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.javaee.aiservice.agent.execution.AgentExecutionService;
import com.javaee.aiservice.agent.execution.approval.AgentApprovalCoordinator;
import com.javaee.aiservice.agent.execution.dispatch.AgentToolDispatcher;
import com.javaee.aiservice.agent.execution.event.AgentProgressBroadcaster;
import com.javaee.aiservice.agent.execution.memory.AgentMemoryContextBridge;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentStepStatus;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.agent.execution.plan.AgentPlanner;
import com.javaee.aiservice.agent.execution.reflection.AgentReflection;
import com.javaee.aiservice.agent.execution.synthesis.AgentAnswerSynthesizer;
import com.javaee.aiservice.agent.execution.synthesis.AgentAnswerSynthesizer.SynthesisOutcome;
import com.javaee.aiservice.agent.execution.task.AgentTaskRegistry;
import com.javaee.aiservice.agent.execution.tool.AgentToolRegistry;
import com.javaee.aiservice.conversation.model.ConversationMessageType;
import com.javaee.aiservice.internal.InternalService;
import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;
import com.javaee.aiservice.taskrun.recovery.AgentRunStore;
import com.javaee.aiservice.taskrun.recovery.RecoveryJson;
import com.javaee.common.utils.UserBucketUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.OBJECT_MAPPER;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.asString;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.convertToolResults;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.intValue;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.progressOf;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.publishTaskEvent;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.safeJson;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Execution state initialization/resume, durable checkpoint & snapshot projection,
 * and final response map assembly for {@link AgentExecutionService}.
 */
public final class AgentRunStateHelper {

    private static final Logger log = LoggerFactory.getLogger(AgentExecutionService.class);

    public static final class RunState {
        public final String traceId;
        public final String conversationId;
        public final Map<String, Object> context;
        public final List<AgentPlanStep> plan;
        public final List<AgentToolResult> toolResults;
        public final List<AgentReflection> reflections;
        public final List<Map<String, Object>> timeline;
        public final Set<String> executedSignatures;
        public final int startIteration;
        public int toolCallCount;
        public int iterations;
        public boolean requiresAction;
        public String stoppedReason;

        private RunState(String traceId,
                         String conversationId,
                         Map<String, Object> context,
                         List<AgentPlanStep> plan,
                         List<AgentToolResult> toolResults,
                         List<AgentReflection> reflections,
                         List<Map<String, Object>> timeline,
                         Set<String> executedSignatures,
                         int startIteration,
                         int toolCallCount,
                         int iterations,
                         String stoppedReason) {
            this.traceId = traceId;
            this.conversationId = conversationId;
            this.context = context;
            this.plan = plan;
            this.toolResults = toolResults;
            this.reflections = reflections;
            this.timeline = timeline;
            this.executedSignatures = executedSignatures;
            this.startIteration = startIteration;
            this.toolCallCount = toolCallCount;
            this.iterations = iterations;
            this.requiresAction = false;
            this.stoppedReason = stoppedReason;
        }
    }

    private AgentRunStateHelper() {
    }

    @SuppressWarnings("unchecked")
    public static RunState initializeOrResume(AgentExecutionRequest request,
                                              String userId,
                                              String currentRole,
                                              AgentRecoveryScope recovering,
                                              AgentTaskRegistry taskRegistry,
                                              AgentApprovalCoordinator approvalCoordinator,
                                              AgentMemoryContextBridge memoryBridge,
                                              AgentPlanner planner,
                                              AgentProgressBroadcaster progressBroadcaster) {
        String continueTraceId = request.getContinueTraceId();
        if (recovering != null && !recovering.checkpoint.isEmpty() || continueTraceId != null && !continueTraceId.isBlank()) {
            Map<String, Object> existingSnapshot = recovering != null ? recovering.checkpoint : taskRegistry.get(continueTraceId);
            if (existingSnapshot == null || existingSnapshot.isEmpty()) {
                throw new IllegalArgumentException("续接任务不存在: " + continueTraceId);
            }
            approvalCoordinator.assertSnapshotAndConversationOwner(existingSnapshot, userId, "无权续接该任务");
            String traceId = recovering != null ? recovering.run.id() : continueTraceId;
            String conversationId = asString(existingSnapshot.get("conversationId"));
            Map<String, Object> context = existingSnapshot.get("context") instanceof Map<?, ?> raw
                    ? new HashMap<>((Map<String, Object>) raw) : new HashMap<>();
            List<AgentPlanStep> plan = existingSnapshot.get("plan") instanceof List<?> rawPlan
                    ? rawPlan.stream().map(AgentValueUtils::toPlanStep).filter(Objects::nonNull)
                    .collect(Collectors.toCollection(ArrayList::new)) : new ArrayList<>();
            List<AgentToolResult> toolResults = convertToolResults(existingSnapshot.get("toolResults"));
            List<AgentReflection> reflections = existingSnapshot.get("reflections") instanceof List<?> rawRefl
                    ? rawRefl.stream().filter(AgentReflection.class::isInstance).map(AgentReflection.class::cast)
                    .collect(Collectors.toCollection(ArrayList::new)) : new ArrayList<>();
            List<Map<String, Object>> timeline = existingSnapshot.get("timeline") instanceof List<?> rawTimeline
                    ? new ArrayList<>((List<Map<String, Object>>) rawTimeline) : new ArrayList<>();
            Set<String> executedSignatures = new LinkedHashSet<>();
            for (AgentToolResult tr : toolResults) {
                executedSignatures.add(tr.getToolName() + ":" + safeJson(tr.getData()));
            }
            int iterations = intValue(existingSnapshot.get("iterations"), 0);
            int pendingIteration = planner.firstRunnableIteration(plan);
            int startIteration = recovering != null ? Math.max(1, iterations)
                    : pendingIteration > 0 ? pendingIteration : iterations + 1;
            int toolCallCount = intValue(existingSnapshot.get("toolCallCount"), 0);

            if (recovering == null || recovering.checkpoint.containsKey("userContinuation")) {
                Map<String, Object> userSupplement = memoryBridge.mergeContext(conversationId, request.getContext());
                userSupplement.put("userSupplement", request.getTask());
                context.putAll(userSupplement);
            }
            context.put("traceId", traceId);
            context.put("userId", userId);
            context.putIfAbsent("bucketName", UserBucketUtils.bucketNameForUser(userId));

            log.info("续接Agent任务: traceId={}, startIteration={}, supplementChars={}",
                    traceId, startIteration, request.getTask().codePointCount(0, request.getTask().length()));
            publishTaskEvent(progressBroadcaster, "task_continued", traceId, userId, "running",
                    progressOf(toolCallCount, Math.max(1, intValue(request.getMaxToolCalls(), 8))),
                    "Agent 任务续接，用户补充: " + request.getTask(), Map.of("supplement", request.getTask()));
            return new RunState(traceId, conversationId, context, plan, toolResults, reflections,
                    timeline, executedSignatures, startIteration, toolCallCount, iterations, "continued");
        }

        String traceId = recovering != null ? recovering.run.id() : UUID.randomUUID().toString();
        String conversationId = memoryBridge.ensureConversation(request.getConversationId(), userId);
        Map<String, Object> context = memoryBridge.mergeContext(conversationId, request.getContext());
        context.put("userId", userId);
        context.put("role", currentRole);
        context.put("traceId", traceId);
        context.put("knowledgeBaseId", valueOrDefault(request.getKnowledgeBaseId(), "default"));
        context.putIfAbsent("bucketName", UserBucketUtils.bucketNameForUser(userId));

        log.info("开始执行Agent链路: traceId={}, conversationId={}, taskChars={}",
                traceId, conversationId, request.getTask().codePointCount(0, request.getTask().length()));
        publishTaskEvent(progressBroadcaster, "task_started", traceId, userId, "running", 0,
                "Agent 任务开始", Map.of("task", request.getTask()));

        return new RunState(traceId, conversationId, context, new ArrayList<>(), new ArrayList<>(),
                new ArrayList<>(), new ArrayList<>(), new LinkedHashSet<>(), 1, 0, 0, "completed");
    }

    public static AgentRunStore.Run submitOrReuseDurable(AgentRunStore durableStore,
                                                         AgentMemoryContextBridge memoryBridge,
                                                         String owner,
                                                         AgentExecutionRequest request,
                                                         String asyncId) {
        request.setUserId(owner);
        if (isBlank(request.getClientRequestId())) {
            request.setClientRequestId(UUID.randomUUID().toString());
        }
        Map<String, Object> payload = OBJECT_MAPPER.convertValue(request, new TypeReference<>() {});
        var old = durableStore.findRequest(owner, request.getClientRequestId());
        if (old.isPresent()) {
            if ((asyncId == null) != (old.get().asyncJobId() == null)) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "CLIENT_REQUEST_CHANNEL_CONFLICT");
            }
            if (!RecoveryJson.digest(old.get().request()).equals(RecoveryJson.digest(payload))) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "CLIENT_REQUEST_CONFLICT");
            }
            return old.get();
        }
        String conversation = memoryBridge.ensureConversation(request.getConversationId(), owner);
        return durableStore.submit(owner, conversation, request.getClientRequestId(), asyncId, payload);
    }

    public static AgentExecutionRequest prepareClaimedDurableRequest(AgentRecoveryScope scope, AgentRunStore.Claim claim) {
        AgentExecutionRequest request = OBJECT_MAPPER.convertValue(claim.run().request(), AgentExecutionRequest.class);
        request.setConversationId(claim.run().conversationId());
        request.setContinueTraceId(null);
        if (scope.checkpoint.get("userContinuation") instanceof Map<?, ?> input) {
            AgentExecutionRequest supplement = OBJECT_MAPPER.convertValue(input, AgentExecutionRequest.class);
            request.setClientRequestId(supplement.getClientRequestId());
            request.setContext(supplement.getContext());
            request.setTask(supplement.getTask());
            request.setDryRun(false);
        }
        if (scope.checkpoint.containsKey("approvalClientRequestId")) {
            request.setClientRequestId(String.valueOf(scope.checkpoint.get("approvalClientRequestId")));
        }
        return request;
    }

    public static void finishDurableClaim(AgentRunStore durableStore,
                                          AgentRunStore.Lease lease,
                                          Map<String, Object> result) {
        durableStore.checkDeadline(lease);
        String raw = String.valueOf(result.get("status"));
        String state = switch (raw) {
            case "success" -> "SUCCEEDED";
            case "cancelled" -> "CANCELLED";
            case "action_required", "planned" -> "WAITING_INPUT";
            default -> "FAILED";
        };
        String reason = null;
        if ("WAITING_INPUT".equals(state)) {
            reason = "planned".equals(raw) ? "PLAN_CONFIRMATION" : "USER_ACTION";
            for (AgentToolResult r : convertToolResults(result.get("toolResults"))) {
                if (r.isRequiresAction() && r.getData().containsKey("recoveryReason")) {
                    reason = String.valueOf(r.getData().get("recoveryReason"));
                }
            }
        }
        durableStore.finish(lease, state, reason, result);
    }

    public static Map<String, Object> buildDurableSnapshot(AgentRunStore durableStore, AgentRunStore.Run run) {
        Map<String, Object> out = new LinkedHashMap<>(run.result().isEmpty() ? run.checkpoint() : run.result());
        out.remove("userContinuation");
        out.remove("request");
        out.remove("finalAnswer");
        out.put("traceId", run.id());
        out.put("conversationId", run.conversationId());
        out.put("userId", run.owner());
        out.put("status", switch (run.status()) {
            case "SUCCEEDED" -> "success";
            case "FAILED" -> "error";
            case "WAITING_INPUT" -> "action_required";
            case "CANCELLED" -> "cancelled";
            default -> "running";
        });
        out.put("budget", durableStore.budget(run.owner(), run.id()));
        if (run.reason() != null) {
            out.put("recoveryReason", run.reason());
        }
        return out;
    }

    public static void saveRecoveryCheckpoint(AgentRunStore durableStore,
                                              String phase,
                                              AgentExecutionRequest request,
                                              RunState state,
                                              int iteration) {
        AgentRecoveryScope scope = AgentExecutionContextHolder.getRecoveryScope();
        if (scope == null) {
            return;
        }
        scope.assertLive();
        Map<String, Object> cp = new LinkedHashMap<>();
        cp.put("schemaVersion", 1);
        cp.put("phase", phase);
        cp.put("traceId", state.traceId);
        cp.put("conversationId", state.conversationId);
        cp.put("userId", request.getUserId());
        cp.put("task", request.getTask());
        cp.put("plan", state.plan);
        cp.put("toolResults", state.toolResults);
        cp.put("reflections", state.reflections);
        cp.put("timeline", state.timeline);
        cp.put("context", state.context);
        cp.put("iterations", iteration);
        cp.put("toolCallCount", state.toolCallCount);
        cp.put("memoryClientRequestId", request.getClientRequestId());
        if (request.getMemoryTurnContext() != null) {
            cp.put("currentUserSequence", request.getMemoryTurnContext().currentUserSequence());
        }
        if ("FINALIZE".equals(phase) && "FINALIZE".equals(scope.checkpoint.get("phase")) && scope.checkpoint.containsKey("finalAnswer")) {
            cp.put("finalAnswer", scope.checkpoint.get("finalAnswer"));
        }
        if (scope.checkpoint.containsKey("userContinuation")) {
            cp.put("userContinuation", scope.checkpoint.get("userContinuation"));
        }
        if (scope.checkpoint.containsKey("approvalClientRequestId")) {
            cp.put("approvalClientRequestId", scope.checkpoint.get("approvalClientRequestId"));
        }
        durableStore.checkpoint(scope.lease, cp);
        scope.checkpoint = cp;
    }

    public static int executeIterationSteps(List<AgentPlanStep> iterationPlan,
                                            AgentExecutionRequest request,
                                            String userId,
                                            int iteration,
                                            int maxToolCalls,
                                            int persistedMessageOrdinal,
                                            RunState state,
                                            AgentRecoveryScope recovering,
                                            AgentPlanner planner,
                                            AgentToolDispatcher toolDispatcher,
                                            AgentApprovalCoordinator approvalCoordinator,
                                            AgentMemoryContextBridge memoryBridge,
                                            InternalService internalService,
                                            AgentRunStore durableStore,
                                            AgentProgressBroadcaster progressBroadcaster) {
        int ordinal = persistedMessageOrdinal;
        for (AgentPlanStep step : iterationPlan) {
            if (AgentStepStatus.isTerminal(step.getStatus())) {
                continue;
            }
            approvalCoordinator.refreshStepParamsFromContext(step, state.context);
            String approvalToken = approvalCoordinator.approvalTokenFrom(request);
            if (!isBlank(approvalToken)) {
                step.getParams().put("agentApprovalToken", approvalToken);
            }
            if (Boolean.TRUE.equals(request.getDryRun())) {
                step.setStatus(AgentStepStatus.PLANNED.value());
                publishTaskEvent(progressBroadcaster, "step_planned", state.traceId, userId, step.getStatus(),
                        progressOf(state.plan.size(), maxToolCalls), "步骤已规划: " + step.getToolName(),
                        toolDispatcher.timelineEvent(iteration, step, null));
                continue;
            }
            if (state.toolCallCount >= maxToolCalls) {
                if (AgentExecutionContextHolder.getRecoveryScope() != null) {
                    throw new AgentRunStore.BudgetExceeded("BUDGET_TOOL_CALLS_EXCEEDED");
                }
                AgentToolResult limitErr = AgentToolResult.error(step.getToolName(), "已达到工具调用上限: " + maxToolCalls);
                toolDispatcher.decorateResult(limitErr, step, System.currentTimeMillis());
                step.setStatus(limitErr.getStatus());
                step.setObservation(limitErr.getMessage());
                state.toolResults.add(limitErr);
                state.stoppedReason = "tool_call_limit";
                break;
            }
            if (!planner.areDependenciesSatisfied(step, state.plan)) {
                AgentToolResult depErr = AgentToolResult.error(step.getToolName(), "依赖步骤未成功完成: " + step.getDependsOn());
                toolDispatcher.decorateResult(depErr, step, System.currentTimeMillis());
                step.setStatus(AgentStepStatus.BLOCKED.value());
                step.setObservation(depErr.getMessage());
                state.toolResults.add(depErr);
                state.timeline.add(toolDispatcher.timelineEvent(iteration, step, depErr));
                state.stoppedReason = "dependency_failed";
                break;
            }
            String signature = step.getToolName() + ":" + safeJson(step.getParams());
            if (recovering == null && state.executedSignatures.contains(signature) && !"direct-answer".equals(step.getToolName())) {
                step.setStatus(AgentStepStatus.SKIPPED.value());
                step.setObservation("跳过重复工具调用");
                state.timeline.add(toolDispatcher.timelineEvent(iteration, step, null));
                continue;
            }
            state.executedSignatures.add(signature);

            toolDispatcher.removePreviousActionRequiredResult(state.toolResults, step);
            String durableToolCallId = state.traceId + ":" + ordinal;
            memoryBridge.persistToolAuditMessage(request, ordinal++,
                    ConversationMessageType.TOOL_CALL, durableToolCallId,
                    safeJson(Map.of("toolName", valueOrDefault(step.getToolName(), "unknown"),
                            "stepId", valueOrDefault(step.getId(), "unknown"))));
            AgentToolResult result = toolDispatcher.runStepWithRetry(step, request, state.context, iteration, state.timeline);
            memoryBridge.persistToolAuditMessage(request, ordinal++,
                    ConversationMessageType.TOOL_RESULT, durableToolCallId,
                    safeJson(Map.of("toolName", valueOrDefault(result.getToolName(), "unknown"),
                            "status", valueOrDefault(result.getStatus(), "unknown"))));
            publishTaskEvent(progressBroadcaster, "step_finished", state.traceId, userId, step.getStatus(),
                    progressOf(state.toolCallCount + 1, maxToolCalls), result.getMessage(),
                    toolDispatcher.timelineEvent(iteration, step, result));
            state.toolResults.add(result);
            state.toolCallCount++;
            toolDispatcher.mergeToolResultIntoContext(state.context, result, step);
            internalService.logAudit(step.getToolName(), step.getParams(), OBJECT_MAPPER.convertValue(result, new TypeReference<>() {}));
            saveRecoveryCheckpoint(durableStore, result.isRequiresAction() ? "WAITING" : "TOOLS", request, state, iteration);

            if ("error".equals(result.getStatus()) || result.isRequiresAction()) {
                state.requiresAction = result.isRequiresAction();
                state.stoppedReason = result.isRequiresAction() ? "action_required" : "tool_error";
                break;
            }
        }
        return ordinal;
    }

    public static Map<String, Object> finalizeAndPublishResponse(AgentExecutionRequest request,
                                                                 String userId,
                                                                 String executionId,
                                                                 long startedAt,
                                                                 RunState state,
                                                                 SynthesisOutcome synthesis,
                                                                 AgentApprovalCoordinator approvalCoordinator,
                                                                 AgentMemoryContextBridge memoryBridge,
                                                                 AgentAnswerSynthesizer answerSynthesizer,
                                                                 AgentToolRegistry toolRegistry,
                                                                 AgentTaskRegistry taskRegistry,
                                                                 AgentProgressBroadcaster progressBroadcaster) {
        Map<String, Object> pendingApproval = state.requiresAction
                ? approvalCoordinator.pendingApprovalFrom(state.plan, state.toolResults) : Map.of();
        Map<String, Object> pendingUserInput = state.requiresAction
                ? approvalCoordinator.pendingUserInputFrom(state.plan, state.toolResults, state.traceId) : Map.of();
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "cancelled".equals(state.stoppedReason) ? "cancelled"
                : state.requiresAction ? "action_required" : answerSynthesizer.resolveStatus(state.toolResults));
        response.put("traceId", state.traceId);
        response.put("conversationId", state.conversationId);
        response.put("task", request.getTask());
        response.put("plan", state.plan);
        response.put("toolResults", state.toolResults);
        response.put("reflections", Boolean.FALSE.equals(request.getReturnIntermediateSteps()) ? List.of() : state.reflections);
        response.put("timeline", Boolean.FALSE.equals(request.getReturnIntermediateSteps()) ? List.of() : state.timeline);
        response.put("answer", synthesis.finalAnswer());
        response.put("references", synthesis.finalReferences());
        response.put("context", memoryBridge.currentConversationContext(state.conversationId));
        response.put("availableTools", toolRegistry.list());
        response.put("iterations", state.iterations);
        response.put("toolCallCount", state.toolCallCount);
        response.put("stoppedReason", state.stoppedReason);
        response.put("durationMs", System.currentTimeMillis() - startedAt);
        response.put("userId", userId);
        if (!pendingApproval.isEmpty()) {
            response.put("pendingApproval", pendingApproval);
        } else if (!pendingUserInput.isEmpty()) {
            response.put("pendingUserInput", pendingUserInput);
        }
        taskRegistry.save(state.traceId, response);
        taskRegistry.finishRun(state.traceId, executionId, String.valueOf(response.get("status")));
        if (state.requiresAction) {
            publishTaskEvent(progressBroadcaster, "task_waiting_user", state.traceId, userId,
                    String.valueOf(response.get("status")), 95, "Agent 任务等待用户确认或补充信息", response);
        } else {
            publishTaskEvent(progressBroadcaster, "task_finished", state.traceId, userId,
                    String.valueOf(response.get("status")), 100, "Agent 任务结束: " + state.stoppedReason, response);
        }
        return response;
    }
}

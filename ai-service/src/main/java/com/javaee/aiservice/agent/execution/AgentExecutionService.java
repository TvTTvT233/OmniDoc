package com.javaee.aiservice.agent.execution;

import com.fasterxml.jackson.core.type.TypeReference;
import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.agent.KnowledgeIndexAgent;
import com.javaee.aiservice.agent.PromptEngineeringService;
import com.javaee.aiservice.agent.execution.approval.AgentApprovalCoordinator;
import com.javaee.aiservice.agent.execution.approval.AgentApprovalService;
import com.javaee.aiservice.agent.execution.dispatch.AgentToolDispatcher;
import com.javaee.aiservice.agent.execution.dispatch.handler.AgentToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.DocumentToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.FileManagementToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.McpToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.RagKnowledgeToolHandler;
import com.javaee.aiservice.agent.execution.dispatch.handler.TextAnalysisToolHandler;
import com.javaee.aiservice.agent.execution.event.AgentProgressBroadcaster;
import com.javaee.aiservice.agent.execution.mcp.contract.McpToolGateway;
import com.javaee.aiservice.agent.execution.memory.AgentMemoryContextBridge;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.agent.execution.plan.AgentPlanner;
import com.javaee.aiservice.agent.execution.plan.AgentPlanner.IterationOutcome;
import com.javaee.aiservice.agent.execution.reflection.AgentReflectionService;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder.ProtocolRunScope;
import com.javaee.aiservice.agent.execution.support.AgentRunStateHelper;
import com.javaee.aiservice.agent.execution.support.AgentRunStateHelper.RunState;
import com.javaee.aiservice.agent.execution.synthesis.AgentAnswerSynthesizer;
import com.javaee.aiservice.agent.execution.synthesis.AgentAnswerSynthesizer.SynthesisOutcome;
import com.javaee.aiservice.agent.execution.task.AgentTaskRegistry;
import com.javaee.aiservice.agent.execution.tool.AgentToolDefinition;
import com.javaee.aiservice.agent.execution.tool.AgentToolRegistry;
import com.javaee.aiservice.client.DocumentServiceClient;
import com.javaee.aiservice.consistency.CurrentGenerationRetrieval;
import com.javaee.aiservice.consistency.IndexContracts;
import com.javaee.aiservice.conversation.ContextManager;
import com.javaee.aiservice.conversation.ConversationManager;
import com.javaee.aiservice.internal.InternalService;
import com.javaee.aiservice.memory.context.MemoryContextBuilder;
import com.javaee.aiservice.memory.summary.ConversationSummaryUpdater;
import com.javaee.aiservice.rag.KnowledgeBase;
import com.javaee.aiservice.review.memory.CaseMemoryAnswer;
import com.javaee.aiservice.security.BucketPermissionService;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.AIService;
import com.javaee.aiservice.service.FileDeleteService;
import com.javaee.aiservice.service.FileDownloadService;
import com.javaee.aiservice.service.FileVersionService;
import com.javaee.aiservice.service.MinIOService;
import com.javaee.aiservice.service.RecycleBinService;
import com.javaee.aiservice.skills.SkillExecutorService;
import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;
import com.javaee.aiservice.taskrun.recovery.AgentRunStore;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.OBJECT_MAPPER;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.intValue;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.publishTaskEvent;

/**
 * Top-level Agent execution state machine & orchestration facade:
 * plan -> execute tools -> reflect/replan -> synthesize answer -> persist conversation.
 */
@Service
public class AgentExecutionService {

    private record Components(
            AgentPlanner planner,
            AgentToolDispatcher toolDispatcher,
            AgentApprovalCoordinator approvalCoordinator,
            AgentMemoryContextBridge memoryBridge,
            AgentAnswerSynthesizer answerSynthesizer
    ) {
    }

    private final boolean springConstructed;
    private final AgentPlanner planner;
    private final AgentToolDispatcher toolDispatcher;
    private final AgentApprovalCoordinator approvalCoordinator;
    private final AgentMemoryContextBridge memoryBridge;
    private final AgentAnswerSynthesizer answerSynthesizer;

    // Orchestration & legacy unit-test ReflectionTestUtils compatibility fields
    private ChatService chatService;
    private PromptEngineeringService promptEngineeringService;
    private AIService aiService;
    private KnowledgeBase knowledgeBase;
    private CurrentGenerationRetrieval currentGenerations;
    @SuppressWarnings("unused")
    private KnowledgeIndexAgent knowledgeIndexAgent;
    private ConversationManager conversationManager;
    private ContextManager contextManager;
    private MemoryContextBuilder memoryContextBuilder;
    private ConversationSummaryUpdater conversationSummaryUpdater;
    private InternalService internalService;
    private FileDownloadService fileDownloadService;
    private FileDeleteService fileDeleteService;
    private FileVersionService fileVersionService;
    private RecycleBinService recycleBinService;
    @SuppressWarnings("unused")
    private MinIOService minIOService;
    @SuppressWarnings("unused")
    private BucketPermissionService bucketPermissionService;
    private DocumentServiceClient documentServiceClient;
    private SkillExecutorService skillExecutorService;
    private AgentToolRegistry toolRegistry;
    private AgentApprovalService agentApprovalService;
    private RequestUserContext requestUserContext;
    private AgentTaskRegistry taskRegistry;
    private AgentProgressBroadcaster progressBroadcaster;
    private AgentReflectionService reflectionService;
    private McpToolGateway mcpToolGateway;
    private boolean defaultReflectionEnabled;
    private int mcpMaxResultChars = 30_000;
    private AgentRunStore durableStore;
    private CaseMemoryAnswer caseMemoryAnswer;

    public AgentExecutionService() {
        this.springConstructed = false;
        this.planner = null;
        this.toolDispatcher = null;
        this.approvalCoordinator = null;
        this.memoryBridge = null;
        this.answerSynthesizer = null;
    }

    @Autowired
    public AgentExecutionService(
            AgentPlanner planner,
            AgentToolDispatcher toolDispatcher,
            AgentApprovalCoordinator approvalCoordinator,
            AgentMemoryContextBridge memoryBridge,
            AgentAnswerSynthesizer answerSynthesizer,
            AgentToolRegistry toolRegistry,
            RequestUserContext requestUserContext,
            AgentTaskRegistry taskRegistry,
            InternalService internalService,
            @Nullable AgentProgressBroadcaster progressBroadcaster,
            @Nullable AgentRunStore durableStore,
            @Nullable CaseMemoryAnswer caseMemoryAnswer,
            @Value("${ai.agent.reflection.enabled:true}") boolean defaultReflectionEnabled
    ) {
        this.springConstructed = true;
        this.planner = planner;
        this.toolDispatcher = toolDispatcher;
        this.approvalCoordinator = approvalCoordinator;
        this.memoryBridge = memoryBridge;
        this.answerSynthesizer = answerSynthesizer;
        this.toolRegistry = toolRegistry;
        this.requestUserContext = requestUserContext;
        this.taskRegistry = taskRegistry;
        this.internalService = internalService;
        this.progressBroadcaster = progressBroadcaster;
        this.durableStore = durableStore;
        this.caseMemoryAnswer = caseMemoryAnswer;
        this.defaultReflectionEnabled = defaultReflectionEnabled;
    }

    private Components components() {
        if (springConstructed) {
            return new Components(planner, toolDispatcher, approvalCoordinator, memoryBridge, answerSynthesizer);
        }
        AgentMemoryContextBridge bridge = new AgentMemoryContextBridge(
                chatService, conversationManager, contextManager, memoryContextBuilder, conversationSummaryUpdater, durableStore);
        AgentApprovalCoordinator approvals = new AgentApprovalCoordinator(
                toolRegistry, agentApprovalService, taskRegistry, conversationManager, progressBroadcaster, durableStore);
        AgentPlanner dynamicPlanner = new AgentPlanner(
                toolRegistry, bridge, reflectionService, requestUserContext, progressBroadcaster);
        McpToolHandler mcpHandler = new McpToolHandler(mcpToolGateway, mcpMaxResultChars);
        DocumentToolHandler docHandler = new DocumentToolHandler(documentServiceClient);
        List<AgentToolHandler> handlers = List.of(
                mcpHandler,
                new RagKnowledgeToolHandler(knowledgeBase, promptEngineeringService, currentGenerations, bridge),
                docHandler,
                new FileManagementToolHandler(fileDownloadService, fileDeleteService, fileVersionService,
                        recycleBinService, skillExecutorService, requestUserContext, docHandler),
                new TextAnalysisToolHandler(aiService, bridge)
        );
        AgentToolDispatcher dispatcher = AgentToolDispatcher.forLegacyTest(
                toolRegistry, handlers, mcpHandler, approvals, internalService, taskRegistry, durableStore);
        AgentAnswerSynthesizer synthesizer = new AgentAnswerSynthesizer(bridge, currentGenerations);
        return new Components(dynamicPlanner, dispatcher, approvals, bridge, synthesizer);
    }

    public boolean recoveryEnabled() {
        return durableStore != null;
    }

    public AgentRunStore.Run submitDurable(AgentExecutionRequest request, String asyncId) {
        validateRequest(request);
        return AgentRunStateHelper.submitOrReuseDurable(
                durableStore, components().memoryBridge(), requestUserContext.getRequiredUserId(), request, asyncId);
    }

    /** Trusted worker entry. Owner is taken from the durable record, never a Rabbit payload. */
    public Map<String, Object> executeDurable(String owner, String id) {
        if (!requestUserContext.getRequiredUserId().equals(owner)) {
            throw new SecurityException("Task owner mismatch");
        }
        AgentRunStore.Claim claim = durableStore.claim(owner, id, UUID.randomUUID().toString());
        if (claim.lease() == null) {
            return durableSnapshot(claim.run());
        }
        try (AgentRecoveryScope scope = new AgentRecoveryScope(durableStore, claim)) {
            AgentExecutionContextHolder.setRecoveryScope(scope);
            AgentExecutionRequest request = AgentRunStateHelper.prepareClaimedDurableRequest(scope, claim);
            Map<String, Object> result = execute(request, claim.run().asyncJobId(), null);
            AgentRunStateHelper.finishDurableClaim(durableStore, claim.lease(), result);
            return result;
        } catch (AgentRunStore.BudgetExceeded exhausted) {
            durableStore.finishBudget(claim.lease(), exhausted.getMessage());
            return durableSnapshot(durableStore.findOwned(owner, id).orElseThrow());
        } finally {
            AgentExecutionContextHolder.clearRecoveryScope();
        }
    }

    public Map<String, Object> durableSnapshot(AgentRunStore.Run run) {
        return AgentRunStateHelper.buildDurableSnapshot(durableStore, run);
    }

    public boolean cancelDurable(String traceId) {
        return durableStore.cancel(requestUserContext.getRequiredUserId(), traceId);
    }

    public boolean deleteDurable(String traceId) {
        durableStore.deleteOwned(requestUserContext.getRequiredUserId(), traceId);
        return true;
    }

    public Map<String, Object> execute(AgentExecutionRequest request) {
        return execute(request, null, null);
    }

    /** Server-only association; never deserialized from the request body. */
    public Map<String, Object> execute(AgentExecutionRequest request, String asyncJobId, Consumer<String> onTraceCreated) {
        validateRequest(request);
        AgentRecoveryScope recovering = AgentExecutionContextHolder.getRecoveryScope();

        if (caseMemoryAnswer != null && recovering == null && asyncJobId == null && isBlank(request.getContinueTraceId())) {
            Object receipt = request.getContext() == null ? null : request.getContext().get("caseReviewReceipt");
            var review = caseMemoryAnswer.reviewQuestion(requestUserContext.getRequiredUserId(), request.getConversationId(),
                    request.getTask(), receipt instanceof String key ? key : null);
            if (review.isPresent()) {
                return review.get();
            }
        }
        if (durableStore != null && recovering == null) {
            AgentRunStore.Run run;
            if (!isBlank(request.getContinueTraceId())) {
                if (isBlank(request.getClientRequestId())) {
                    request.setClientRequestId(UUID.randomUUID().toString());
                }
                run = durableStore.resume(requestUserContext.getRequiredUserId(), request.getContinueTraceId(),
                        OBJECT_MAPPER.convertValue(request, new TypeReference<>() {}));
            } else {
                run = submitDurable(request, asyncJobId);
            }
            if (onTraceCreated != null) {
                onTraceCreated.accept(run.id());
            }
            return executeDurable(run.owner(), run.id());
        }

        Components comps = components();
        long startedAt = System.currentTimeMillis();
        String userId = requestUserContext.getRequiredUserId();
        request.setUserId(userId);

        if (caseMemoryAnswer != null && isBlank(request.getContinueTraceId())) {
            var scoped = caseMemoryAnswer.answer(userId, request.getConversationId(), request.getTask(),
                    request.getClientRequestId(), recovering == null ? null : recovering.lease.id());
            if (scoped.isPresent()) {
                return scoped.get();
            }
        }

        RunState state = AgentRunStateHelper.initializeOrResume(
                request, userId, requestUserContext.getCurrentRole(), recovering, taskRegistry,
                comps.approvalCoordinator(), comps.memoryBridge(), comps.planner(), progressBroadcaster);

        String executionId = taskRegistry.beginRun(
                state.traceId, Map.of("userId", userId, "conversationId", state.conversationId), asyncJobId);
        ProtocolRunScope previousScope = AgentExecutionContextHolder.getProtocolScope();
        AgentExecutionContextHolder.setProtocolScope(new ProtocolRunScope(state.traceId, executionId));
        try {
            if (onTraceCreated != null) {
                onTraceCreated.accept(state.traceId);
            }
            comps.memoryBridge().initializeTurn(request, state.conversationId, userId, state.traceId, recovering);

            int maxIterations = Math.max(1, Math.min(intValue(request.getMaxIterations(), 3), 5));
            int maxToolCalls = Math.max(1, Math.min(intValue(request.getMaxToolCalls(), 8), 20));
            int persistedMessageOrdinal = 1 + Math.max(0, state.toolCallCount) * 2;
            List<AgentPlanStep> reflectionPlan = List.of();
            boolean finalizing = recovering != null && "FINALIZE".equals(recovering.checkpoint.get("phase"));

            for (int iteration = state.startIteration; !finalizing && iteration <= maxIterations; iteration++) {
                state.iterations = iteration;
                if (taskRegistry.isCancelled(state.traceId)) {
                    state.stoppedReason = "cancelled";
                    publishTaskEvent(progressBroadcaster, "task_cancelled", state.traceId, userId, "cancelled", 100,
                            "Agent 任务已取消", Map.of());
                    break;
                }
                List<AgentPlanStep> iterationPlan = comps.planner().runnablePlanForIteration(state.plan, iteration);
                boolean existingIteration = comps.planner().hasExistingIteration(state.plan, iteration);
                if (iterationPlan.isEmpty() && !existingIteration) {
                    iterationPlan = comps.planner().buildIterationPlan(
                            request, state.context, state.plan, state.toolResults, iteration, reflectionPlan);
                    iterationPlan = comps.planner().registerIterationPlan(state.plan, iterationPlan, iteration);
                    reflectionPlan = List.of();
                }
                if (iterationPlan.isEmpty() && !existingIteration) {
                    state.stoppedReason = "no_plan";
                    break;
                }
                AgentRunStateHelper.saveRecoveryCheckpoint(durableStore, "TOOLS", request, state, iteration);

                persistedMessageOrdinal = AgentRunStateHelper.executeIterationSteps(
                        iterationPlan, request, userId, iteration, maxToolCalls, persistedMessageOrdinal,
                        state, recovering, comps.planner(), comps.toolDispatcher(), comps.approvalCoordinator(),
                        comps.memoryBridge(), internalService, durableStore, progressBroadcaster);

                if (Boolean.TRUE.equals(request.getDryRun())) {
                    state.stoppedReason = "dry_run";
                    break;
                }
                if (state.requiresAction || "tool_call_limit".equals(state.stoppedReason)) {
                    break;
                }

                IterationOutcome outcome = comps.planner().evaluateIterationOutcome(
                        request, state.plan, state.toolResults, state.reflections, state.timeline, state.context,
                        iteration, maxIterations, state.traceId, userId, isReflectionEnabled(request), state.stoppedReason);
                state.stoppedReason = outcome.stoppedReason();
                reflectionPlan = outcome.nextReflectionPlan();
                if (!outcome.continueLoop()) {
                    break;
                }
            }

            if (!state.requiresAction) {
                AgentRunStateHelper.saveRecoveryCheckpoint(durableStore, "FINALIZE", request, state, state.iterations);
            }
            SynthesisOutcome synthesis = comps.answerSynthesizer().synthesizeWithEvidenceValidation(
                    request, userId, state.plan, state.toolResults, state.context, state.requiresAction,
                    state.stoppedReason, recovering, durableStore);
            state.stoppedReason = synthesis.stoppedReason();

            comps.memoryBridge().completeTurn(request, state.conversationId, userId, state.traceId,
                    synthesis.finalAnswer(), synthesis.finalReferences(), state.toolResults, state.reflections, state.context);

            return AgentRunStateHelper.finalizeAndPublishResponse(
                    request, userId, executionId, startedAt, state, synthesis,
                    comps.approvalCoordinator(), comps.memoryBridge(), comps.answerSynthesizer(),
                    toolRegistry, taskRegistry, progressBroadcaster);
        } catch (RuntimeException error) {
            taskRegistry.finishRun(state.traceId, executionId, "error");
            throw error;
        } finally {
            AgentExecutionContextHolder.restoreProtocolScope(previousScope);
        }
    }

    public List<AgentToolDefinition> listTools() {
        return toolRegistry.list();
    }

    public Map<String, Object> confirmApproval(AgentExecutionRequest request) {
        String userId = requestUserContext.getRequiredUserId();
        Components comps = components();
        if (durableStore != null) {
            AgentRunStore.Run run = comps.approvalCoordinator().confirmDurableApproval(userId, request);
            return executeDurable(userId, run.id());
        }
        var decision = comps.approvalCoordinator().prepareSnapshotApprovalConfirmation(userId, request);
        return decision.immediateResult() != null ? decision.immediateResult() : execute(decision.resumedRequest());
    }

    public boolean cancelApproval(String token, String userId) {
        return components().approvalCoordinator().cancelApproval(requestUserContext.getRequiredUserId(), token);
    }

    public Map<String, Object> retryStep(String traceId, String stepId, Map<String, Object> overrideParams) {
        if (durableStore != null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "DURABLE_TASK_RETRY_REQUIRES_NEW_REQUEST");
        }
        return components().toolDispatcher().retryHistoricalStep(
                traceId, stepId, overrideParams, requestUserContext.getRequiredUserId());
    }

    private boolean isReflectionEnabled(AgentExecutionRequest request) {
        return request.getReflectionEnabled() == null ? defaultReflectionEnabled : Boolean.TRUE.equals(request.getReflectionEnabled());
    }

    private void validateRequest(AgentExecutionRequest request) {
        if (request == null || isBlank(request.getTask())) {
            throw new IllegalArgumentException("任务描述不能为空");
        }
    }

    // Package & ReflectionTestUtils unit-test compatibility bridges
    String evaluateSuccessCriteria(AgentPlanStep step, AgentToolResult result) { return components().toolDispatcher().evaluateSuccessCriteria(step, result); }
    void resolvePlaceholders(AgentPlanStep step, AgentExecutionRequest request, Map<String, Object> context) { components().toolDispatcher().resolvePlaceholders(step, request, context); }
    @SuppressWarnings("unused") private String buildPlannerPrompt(AgentExecutionRequest req, Map<String, Object> ctx) { return components().planner().buildPlannerPrompt(req, ctx); }
    @SuppressWarnings("unused") private String buildFollowUpPlannerPrompt(AgentExecutionRequest req, Map<String, Object> ctx, List<AgentPlanStep> p, List<AgentToolResult> r, int iter) { return components().planner().buildFollowUpPlannerPrompt(req, ctx, p, r, iter); }
    @SuppressWarnings("unused") private List<AgentPlanStep> fallbackPlan(AgentExecutionRequest req, Map<String, Object> ctx) { return components().planner().fallbackPlan(req, ctx); }
    @SuppressWarnings("unused") private List<AgentPlanStep> normalizePlan(List<AgentPlanStep> plan, AgentExecutionRequest req, Map<String, Object> ctx) { return components().planner().normalizePlan(plan, req, ctx); }
    @SuppressWarnings("unused") private void fillDefaultParams(AgentPlanStep step, AgentExecutionRequest req, Map<String, Object> ctx) { components().planner().fillDefaultParams(step, req, ctx); }
    @SuppressWarnings("unused") private AgentToolResult validateToolParameters(AgentPlanStep step) { return components().toolDispatcher().validateToolParameters(step); }
    @SuppressWarnings("unused") private AgentToolResult executeDocumentWrite(Map<String, Object> params, AgentExecutionRequest req, Map<String, Object> ctx) { return components().toolDispatcher().executeDirect("document-write", params, req, ctx); }
    @SuppressWarnings("unused") private AgentToolResult executeRagAnswer(Map<String, Object> params, AgentExecutionRequest req, Map<String, Object> ctx) { return components().toolDispatcher().executeDirect("rag-answer", params, req, ctx); }
    @SuppressWarnings("unused") private String synthesizeAnswer(AgentExecutionRequest req, List<AgentPlanStep> p, List<AgentToolResult> r, Map<String, Object> ctx, boolean act) { return components().answerSynthesizer().synthesizeAnswer(req, p, r, ctx, act); }
    @SuppressWarnings("unused") private List<IndexContracts.Reference> collectDocumentReferences(List<AgentToolResult> results) { return components().answerSynthesizer().collectDocumentReferences(results); }
}

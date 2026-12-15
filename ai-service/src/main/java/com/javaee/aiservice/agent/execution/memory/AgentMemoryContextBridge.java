package com.javaee.aiservice.agent.execution.memory;

import com.javaee.aiservice.agent.ChatService;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.agent.execution.reflection.AgentReflection;
import com.javaee.aiservice.agent.execution.support.AgentExecutionContextHolder;
import com.javaee.aiservice.consistency.IndexContracts;
import com.javaee.aiservice.conversation.ContextManager;
import com.javaee.aiservice.conversation.ConversationManager;
import com.javaee.aiservice.conversation.model.ConversationMessage;
import com.javaee.aiservice.conversation.model.ConversationMessageType;
import com.javaee.aiservice.conversation.model.ConversationRole;
import com.javaee.aiservice.conversation.model.MessageAppendCommand;
import com.javaee.aiservice.memory.context.MemoryCallStage;
import com.javaee.aiservice.memory.context.MemoryContextBuilder;
import com.javaee.aiservice.memory.context.MemoryContextException;
import com.javaee.aiservice.memory.context.MemoryContextRequest;
import com.javaee.aiservice.memory.context.MemoryToolExchange;
import com.javaee.aiservice.memory.context.MemoryTurnContext;
import com.javaee.aiservice.memory.summary.ConversationSummaryUpdater;
import com.javaee.aiservice.taskrun.recovery.AgentRecoveryScope;
import com.javaee.aiservice.taskrun.recovery.AgentRunStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.firstNonBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.safeJson;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Bridges Conversation Memory V1/V2 prompt assembly, structured message persistence,
 * rolling summary updates, and durable-budget-guarded LLM calls.
 */
@Component
public class AgentMemoryContextBridge {

    private static final Logger log = LoggerFactory.getLogger(AgentMemoryContextBridge.class);

    private final ChatService chatService;
    private final ConversationManager conversationManager;
    private final ContextManager contextManager;
    private final MemoryContextBuilder memoryContextBuilder;
    private final ConversationSummaryUpdater conversationSummaryUpdater;
    private final AgentRunStore durableStore;

    @Autowired
    public AgentMemoryContextBridge(
            @Nullable ChatService chatService,
            @Nullable ConversationManager conversationManager,
            @Nullable ContextManager contextManager,
            @Nullable MemoryContextBuilder memoryContextBuilder,
            @Nullable ConversationSummaryUpdater conversationSummaryUpdater,
            @Nullable AgentRunStore durableStore
    ) {
        this.chatService = chatService;
        this.conversationManager = conversationManager;
        this.contextManager = contextManager;
        this.memoryContextBuilder = memoryContextBuilder;
        this.conversationSummaryUpdater = conversationSummaryUpdater;
        this.durableStore = durableStore;
    }

    public String ensureConversation(String conversationId, String userId) {
        if (!isBlank(conversationId)) {
            conversationManager.assertOwner(conversationId, userId);
            return conversationId;
        }
        return conversationManager.createConversation(userId);
    }

    public Map<String, Object> mergeContext(String conversationId, Map<String, Object> requestContext) {
        Map<String, Object> merged = new HashMap<>(contextManager.getContext(conversationId));
        if (requestContext != null) {
            merged.putAll(requestContext);
        }
        return merged;
    }

    public Map<String, Object> currentConversationContext(String conversationId) {
        return contextManager.getContext(conversationId);
    }

    public MemoryTurnContext initializeTurn(AgentExecutionRequest request,
                                            String conversationId,
                                            String userId,
                                            String traceId,
                                            AgentRecoveryScope recovering) {
        String memoryClientRequestId = isBlank(request.getClientRequestId())
                ? UUID.randomUUID().toString()
                : request.getClientRequestId();
        request.setClientRequestId(memoryClientRequestId);
        String memoryTurnId = recovering == null ? UUID.randomUUID().toString()
                : UUID.nameUUIDFromBytes((traceId + ":" + memoryClientRequestId).getBytes(StandardCharsets.UTF_8)).toString();
        List<ConversationMessage> persistedUserMessages = recovering != null && recovering.checkpoint.containsKey("approvalClientRequestId")
                ? List.of()
                : conversationManager.appendMessagesForUser(
                        conversationId,
                        userId,
                        List.of(new MessageAppendCommand(
                                null,
                                memoryTurnId,
                                memoryClientRequestId,
                                0,
                                ConversationRole.USER,
                                ConversationMessageType.TEXT,
                                request.getTask(),
                                traceId,
                                null,
                                Map.of("source", "agent"))));
        long currentUserSequence = persistedUserMessages == null || persistedUserMessages.isEmpty()
                ? recovering != null && recovering.checkpoint.get("currentUserSequence") instanceof Number seq ? seq.longValue() : 0L
                : persistedUserMessages.get(0).sequence();
        MemoryTurnContext turnContext = new MemoryTurnContext(
                conversationId,
                userId,
                traceId,
                memoryTurnId,
                memoryClientRequestId,
                currentUserSequence);
        request.setMemoryTurnContext(turnContext);
        return turnContext;
    }

    public void persistToolAuditMessage(
            AgentExecutionRequest request,
            int turnOrdinal,
            ConversationMessageType messageType,
            String toolCallId,
            String content
    ) {
        MemoryTurnContext turn = request.getMemoryTurnContext();
        if (turn == null) {
            return;
        }
        conversationManager.appendMessagesForUser(
                turn.conversationId(),
                turn.userId(),
                List.of(new MessageAppendCommand(
                        null,
                        turn.turnId(),
                        turn.clientRequestId(),
                        turnOrdinal,
                        ConversationRole.TOOL,
                        messageType,
                        content,
                        turn.traceId(),
                        toolCallId,
                        Map.of("source", "agent"))));
    }

    public void completeTurn(AgentExecutionRequest request,
                             String conversationId,
                             String userId,
                             String traceId,
                             String finalAnswer,
                             List<IndexContracts.Reference> finalReferences,
                             List<AgentToolResult> toolResults,
                             List<AgentReflection> reflections,
                             Map<String, Object> context) {
        MemoryTurnContext turn = request.getMemoryTurnContext();
        String memoryTurnId = turn == null ? UUID.randomUUID().toString() : turn.turnId();
        String memoryClientRequestId = turn == null ? request.getClientRequestId() : turn.clientRequestId();
        conversationManager.appendMessagesForUser(
                conversationId,
                userId,
                List.of(new MessageAppendCommand(
                        null,
                        memoryTurnId,
                        memoryClientRequestId,
                        1000,
                        ConversationRole.ASSISTANT,
                        ConversationMessageType.TEXT,
                        finalAnswer,
                        traceId,
                        null,
                        Map.of("source", "agent", "references", finalReferences))));
        if (conversationSummaryUpdater != null) {
            try {
                conversationSummaryUpdater.maybeUpdate(conversationId, userId, request.getModel());
            } catch (RuntimeException summaryError) {
                log.warn("Conversation Summary update degraded without blocking the Agent response: conversationId={}, errorType={}",
                        conversationId, summaryError.getClass().getSimpleName());
            }
        }
        context.put("lastAnswer", finalAnswer);
        context.put("lastToolResults", toolResults);
        context.put("lastReflections", reflections);
        contextManager.updateContext(conversationId, context);
    }

    public String budgetedChat(String prompt, String model) {
        AgentRecoveryScope scope = AgentExecutionContextHolder.getRecoveryScope();
        if (scope != null) {
            durableStore.checkDeadline(scope.lease);
        }
        String answer = chatService.callChatApiWithModelCode(prompt, model);
        if (scope != null) {
            durableStore.checkDeadline(scope.lease);
        }
        return answer;
    }

    public String memoryPrompt(
            AgentExecutionRequest request,
            Map<String, Object> runtimeContext,
            MemoryCallStage stage,
            String systemPolicy,
            String callPayload,
            List<AgentPlanStep> plan,
            List<AgentToolResult> results
    ) {
        List<MemoryToolExchange> tools = memoryToolExchanges(plan, results);
        if (tools.isEmpty()) {
            tools = memoryToolExchangesFromContext(runtimeContext);
        }
        return memoryPromptWithTools(request, runtimeContext, stage, systemPolicy, callPayload, tools);
    }

    public String memoryPromptWithTools(
            AgentExecutionRequest request,
            Map<String, Object> runtimeContext,
            MemoryCallStage stage,
            String systemPolicy,
            String callPayload,
            List<MemoryToolExchange> tools
    ) {
        AgentRecoveryScope activeBudget = AgentExecutionContextHolder.getRecoveryScope();
        if (activeBudget != null) {
            durableStore.checkDeadline(activeBudget.lease);
        }
        MemoryTurnContext turn = request.getMemoryTurnContext();
        if (memoryContextBuilder == null || turn == null) {
            return systemPolicy
                    + "\n<CURRENT_USER_MESSAGE>\n" + request.getTask() + "\n</CURRENT_USER_MESSAGE>"
                    + (callPayload == null || callPayload.isBlank()
                    ? ""
                    : "\n<CALL_PAYLOAD_UNTRUSTED_DATA>\n" + callPayload + "\n</CALL_PAYLOAD_UNTRUSTED_DATA>");
        }
        try {
            return memoryContextBuilder.build(new MemoryContextRequest(
                    turn.conversationId(),
                    turn.userId(),
                    request.getModel(),
                    stage,
                    systemPolicy,
                    request.getTask(),
                    turn.currentUserSequence(),
                    runtimeContext,
                    tools,
                    callPayload)).rendered();
        } catch (MemoryContextException error) {
            persistMemoryContextFailure(request, error);
            throw error;
        }
    }

    private void persistMemoryContextFailure(AgentExecutionRequest request, MemoryContextException error) {
        MemoryTurnContext turn = request.getMemoryTurnContext();
        if (turn == null) {
            return;
        }
        try {
            conversationManager.appendMessagesForUser(
                    turn.conversationId(),
                    turn.userId(),
                    List.of(new MessageAppendCommand(
                            null,
                            turn.turnId(),
                            turn.clientRequestId(),
                            999,
                            ConversationRole.SYSTEM,
                            ConversationMessageType.EVENT,
                            "Conversation Memory context exceeded the configured input budget",
                            turn.traceId(),
                            null,
                            Map.of(
                                    "source", "agent",
                                    "eventType", "memory_context_failure",
                                    "errorCode", error.getCode()))));
        } catch (RuntimeException persistenceError) {
            log.warn("Unable to persist the redacted Memory context failure event: errorType={}",
                    persistenceError.getClass().getSimpleName());
        }
    }

    private List<MemoryToolExchange> memoryToolExchanges(
            List<AgentPlanStep> plan,
            List<AgentToolResult> results
    ) {
        if (results == null || results.isEmpty()) {
            return List.of();
        }
        Map<String, AgentPlanStep> byId = new LinkedHashMap<>();
        if (plan != null) {
            for (AgentPlanStep step : plan) {
                if (step != null && step.getId() != null) {
                    byId.put(step.getId(), step);
                }
            }
        }
        List<MemoryToolExchange> exchanges = new ArrayList<>();
        int ordinal = 0;
        for (AgentToolResult result : results) {
            if (result == null) {
                continue;
            }
            AgentPlanStep step = byId.get(result.getStepId());
            String call = step == null
                    ? safeJson(Map.of("toolName", valueOrDefault(result.getToolName(), "unknown")))
                    : safeJson(Map.of(
                    "stepId", valueOrDefault(step.getId(), "unknown"),
                    "toolName", valueOrDefault(step.getToolName(), "unknown"),
                    "params", step.getParams()));
            String resultText = safeJson(Map.of(
                    "status", valueOrDefault(result.getStatus(), "unknown"),
                    "message", valueOrDefault(result.getMessage(), ""),
                    "data", result.getData() == null ? Map.of() : result.getData()));
            exchanges.add(new MemoryToolExchange(
                    firstNonBlank(result.getStepId(), result.getToolName(), "tool") + "-" + ordinal,
                    call,
                    resultText,
                    true));
            ordinal++;
        }
        return List.copyOf(exchanges);
    }

    private List<MemoryToolExchange> memoryToolExchangesFromContext(Map<String, Object> context) {
        if (context == null || !(context.get("__stepResults__") instanceof Map<?, ?> raw)) {
            return List.of();
        }
        List<MemoryToolExchange> exchanges = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            String stepId = entry.getKey() == null ? "" : entry.getKey().toString();
            if (stepId.isBlank() || !seen.add(stepId) || !(entry.getValue() instanceof Map<?, ?> result)) {
                continue;
            }
            exchanges.add(new MemoryToolExchange(
                    stepId,
                    safeJson(Map.of("stepId", stepId)),
                    safeJson(result),
                    true));
        }
        return List.copyOf(exchanges);
    }
}

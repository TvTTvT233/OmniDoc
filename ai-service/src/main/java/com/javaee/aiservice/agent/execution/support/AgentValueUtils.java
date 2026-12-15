package com.javaee.aiservice.agent.execution.support;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.aiservice.agent.execution.event.AgentProgressBroadcaster;
import com.javaee.aiservice.agent.execution.event.AgentProgressEvent;
import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentPlanStep;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.common.utils.UserBucketUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Shared stateless conversion, intent classification, and JSON helpers for Agent execution.
 */
public final class AgentValueUtils {

    public static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private AgentValueUtils() {
    }

    public static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    public static String asString(Object value) {
        return value == null ? null : value.toString();
    }

    public static String valueOrDefault(String value, String defaultValue) {
        return isBlank(value) ? defaultValue : value;
    }

    public static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!isBlank(value)) {
                return value;
            }
        }
        return null;
    }

    public static int intValue(Object value, int defaultValue) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        try {
            return value != null ? Integer.parseInt(value.toString()) : defaultValue;
        } catch (Exception e) {
            return defaultValue;
        }
    }

    public static boolean booleanValue(Object value, boolean defaultValue) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        return value != null ? Boolean.parseBoolean(value.toString()) : defaultValue;
    }

    public static boolean containsAny(String text, String... words) {
        if (text == null) {
            return false;
        }
        for (String word : words) {
            if (text.contains(word)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isDeleteIntent(String text) {
        if (text == null) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        return containsAny(text, "删除", "删掉", "移除", "清除")
                || lower.contains("delete")
                || lower.contains("remove");
    }

    public static boolean isValueMissing(Object value) {
        return value == null || value.toString().trim().isEmpty() || "null".equalsIgnoreCase(value.toString().trim());
    }

    public static String requireParam(Map<String, Object> params, String key) {
        String value = asString(params.get(key));
        if (isBlank(value)) {
            throw new IllegalArgumentException("缺少必要参数: " + key);
        }
        return value;
    }

    public static String defaultUserBucketName(AgentExecutionRequest request,
                                               Map<String, Object> context,
                                               RequestUserContext requestUserContext) {
        String userId = firstNonBlank(
                asString(context == null ? null : context.get("userId")),
                request == null ? null : request.getUserId(),
                requestUserContext == null ? null : requestUserContext.getCurrentUserId().orElse(null)
        );
        return isBlank(userId) ? null : UserBucketUtils.bucketNameForUser(userId);
    }

    public static boolean isMcpToolName(String toolName) {
        return toolName != null && toolName.startsWith("mcp.");
    }

    public static String mcpServerId(String exposedToolName) {
        String[] parts = valueOrDefault(exposedToolName, "").split("\\.");
        return parts.length >= 3 ? parts[1] : "";
    }

    public static String mcpRemoteToolName(String exposedToolName) {
        String[] parts = valueOrDefault(exposedToolName, "").split("\\.");
        return parts.length >= 3 ? parts[parts.length - 1] : "";
    }

    public static boolean hasNoInternetIntent(String task) {
        String normalized = valueOrDefault(task, "").toLowerCase(Locale.ROOT);
        return containsAny(normalized, "不要联网", "禁止联网", "不允许联网", "不联网", "无需联网",
                "仅用本地", "只用本地", "仅使用内部", "只使用内部", "offline", "without internet", "do not browse");
    }

    public static boolean hasExternalSearchIntent(String task) {
        String normalized = valueOrDefault(task, "").toLowerCase(Locale.ROOT);
        return containsAny(normalized, "最新", "当前", "近期", "实时", "今天", "网页", "网站", "互联网",
                "联网", "外部资料", "网络搜索", "网上搜索", "web", "online", "internet", "browse", "current", "latest", "recent");
    }

    public static boolean isInternalMaterialIntent(String task, Map<String, Object> context) {
        String normalized = valueOrDefault(task, "").toLowerCase(Locale.ROOT);
        if (containsAny(normalized, "上传文档", "上传材料", "已上传", "知识库", "文档库", "已有材料",
                "内部材料", "我的文档", "附件内容", "根据文档", "根据材料", "uploaded document", "knowledge base")) {
            return true;
        }
        if (context == null) {
            return false;
        }
        return context.containsKey("uploadedFileIds") || context.containsKey("uploadedDocuments")
                || context.containsKey("attachments") || context.containsKey("documentContent");
    }

    public static String stripJson(String raw) {
        String text = raw.trim();
        if (text.startsWith("```")) {
            text = text.replaceFirst("^```[a-zA-Z]*\\s*", "");
            text = text.replaceFirst("\\s*```$", "");
        }
        int start = text.indexOf('[');
        int end = text.lastIndexOf(']');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    public static String stripObjectJson(String raw) {
        String text = raw.trim();
        if (text.startsWith("```")) {
            text = text.replaceFirst("^```[a-zA-Z]*\\s*", "");
            text = text.replaceFirst("\\s*```$", "");
        }
        int start = text.indexOf('{');
        int end = text.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return text.substring(start, end + 1);
        }
        return text;
    }

    public static Map<String, Object> toMap(Object value) {
        if (value == null) {
            return new HashMap<>();
        }
        return OBJECT_MAPPER.convertValue(value, new TypeReference<>() {});
    }

    public static Map<String, Object> toStringObjectMap(Map<?, ?> map) {
        Map<String, Object> result = new HashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                result.put(entry.getKey().toString(), entry.getValue());
            }
        }
        return result;
    }

    public static String safeJson(Object value) {
        try {
            return OBJECT_MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return String.valueOf(value);
        }
    }

    public static AgentPlanStep toPlanStep(Object item) {
        if (item instanceof AgentPlanStep step) {
            return step;
        }
        if (item instanceof Map<?, ?> map) {
            return OBJECT_MAPPER.convertValue(map, AgentPlanStep.class);
        }
        return null;
    }

    public static List<AgentToolResult> convertToolResults(Object toolResultsObj) {
        List<AgentToolResult> results = new ArrayList<>();
        if (toolResultsObj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof AgentToolResult result) {
                    results.add(result);
                } else if (item instanceof Map<?, ?> map) {
                    results.add(OBJECT_MAPPER.convertValue(map, AgentToolResult.class));
                }
            }
        }
        return results;
    }

    public static AgentPlanStep findStep(Object planObj, String stepId) {
        if (planObj instanceof List<?> list) {
            for (Object item : list) {
                AgentPlanStep step = toPlanStep(item);
                if (step != null && (stepId == null || stepId.equals(step.getId()))) {
                    return step;
                }
            }
        }
        return null;
    }

    public static int progressOf(int current, int total) {
        int safeTotal = Math.max(1, total);
        return Math.max(0, Math.min(95, (int) Math.round((current * 100.0) / safeTotal)));
    }

    public static void publishTaskEvent(AgentProgressBroadcaster progressBroadcaster,
                                        String eventType,
                                        String traceId,
                                        String userId,
                                        String status,
                                        int progress,
                                        String message,
                                        Map<String, Object> payload) {
        if (progressBroadcaster == null) {
            return;
        }
        AgentProgressEvent event = AgentProgressEvent.of(eventType, userId, status, message);
        event.setTraceId(traceId);
        event.setProgress(progress);
        event.setPayload(payload);
        progressBroadcaster.publish(event);
    }
}

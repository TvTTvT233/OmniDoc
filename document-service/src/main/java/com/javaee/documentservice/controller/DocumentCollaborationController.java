package com.javaee.documentservice.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.constant.CommonConstant;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.common.utils.JwtUtils;
import com.javaee.documentservice.collaborate.CollaborateSessionManager;
import com.javaee.documentservice.collaborate.DocumentCollaborationEvent.OnlineCollaborator;
import com.javaee.documentservice.collaborate.DocumentEventBroadcaster;
import com.javaee.documentservice.consistency.DocumentStateException;
import com.javaee.documentservice.entity.Document;
import com.javaee.documentservice.mapper.DocumentMapper;
import com.javaee.documentservice.security.RequestUserContext;
import com.javaee.documentservice.service.DocumentAccessService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 文档实时协同通知与在线状态接口（基于 SSE + Redis Pub/Sub / ZSet）。
 * 所有端点均仅信任已验签的 JWT 安全上下文，并强制校验 documentAccessService.assertCanRead。
 */
@RestController
@RequestMapping("/api/documents")
@Tag(name = "文档协同通知", description = "文档实时版本通知 SSE 订阅与跨实例在线协作者状态接口")
public class DocumentCollaborationController {

    private final DocumentMapper documentMapper;
    private final DocumentAccessService documentAccessService;
    private final RequestUserContext requestUserContext;
    private final DocumentEventBroadcaster eventBroadcaster;
    private final CollaborateSessionManager sessionManager;
    private final ObjectMapper objectMapper;

    public DocumentCollaborationController(
            DocumentMapper documentMapper,
            DocumentAccessService documentAccessService,
            RequestUserContext requestUserContext,
            DocumentEventBroadcaster eventBroadcaster,
            CollaborateSessionManager sessionManager,
            ObjectMapper objectMapper
    ) {
        this.documentMapper = documentMapper;
        this.documentAccessService = documentAccessService;
        this.requestUserContext = requestUserContext;
        this.eventBroadcaster = eventBroadcaster;
        this.sessionManager = sessionManager;
        this.objectMapper = objectMapper;
    }

    @GetMapping("/{id}/events")
    @Operation(summary = "订阅文档实时版本与协同状态事件流 (SSE)")
    public SseEmitter subscribeEvents(
            @PathVariable String id,
            HttpServletRequest request,
            HttpServletResponse response
    ) {
        Long userId = requestUserContext.getRequiredUserId();
        Document document = requireReadableDocument(id, userId);
        String userName = resolveVerifiedUserName(request, userId);

        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");

        return eventBroadcaster.subscribe(id, document.getVersion(), String.valueOf(userId), userName);
    }

    @PostMapping("/{id}/events/heartbeat")
    @Operation(summary = "刷新当前协作者在线状态并获取在线列表")
    public Result<Map<String, Object>> heartbeat(
            @PathVariable String id,
            HttpServletRequest request
    ) {
        Long userId = requestUserContext.getRequiredUserId();
        Document document = requireReadableDocument(id, userId);
        String userName = resolveVerifiedUserName(request, userId);

        List<OnlineCollaborator> onlineUsers = sessionManager.refreshUserPresence(
                id,
                String.valueOf(userId),
                userName
        );
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("documentId", id);
        data.put("version", document.getVersion());
        data.put("onlineUsers", onlineUsers);
        return Result.success(data);
    }

    @PostMapping("/{id}/events/leave")
    @Operation(summary = "主动离开文档协同会话")
    public Result<Void> leave(@PathVariable String id) {
        Long userId = requestUserContext.getRequiredUserId();
        requireReadableDocument(id, userId);
        eventBroadcaster.leave(id, String.valueOf(userId));
        return Result.success();
    }

    @ExceptionHandler(DocumentStateException.class)
    public void handleCollaborationStateException(
            DocumentStateException ex,
            HttpServletResponse response
    ) throws IOException {
        response.setStatus(ex.getStatus());
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(objectMapper.writeValueAsString(
                Map.of("errorCode", ex.getErrorCode(), "message", ex.getMessage())
        ));
    }

    private Document requireReadableDocument(String documentId, Long userId) {
        Document document = documentMapper.selectById(documentId);
        if (document == null || !"active".equals(document.getStatus())) {
            throw new DocumentStateException(404, "DOCUMENT_NOT_FOUND", "文档不存在或已删除");
        }
        try {
            documentAccessService.assertCanRead(document, userId);
        } catch (BusinessException ex) {
            throw new DocumentStateException(403, "DOCUMENT_ACCESS_DENIED", ex.getMessage());
        }
        return document;
    }

    private String resolveVerifiedUserName(HttpServletRequest request, Long userId) {
        if (request != null) {
            String authHeader = request.getHeader(CommonConstant.HTTP_HEADER_AUTHORIZATION);
            if (authHeader != null && authHeader.startsWith(CommonConstant.TOKEN_PREFIX)) {
                try {
                    String token = authHeader.substring(CommonConstant.TOKEN_PREFIX.length());
                    String username = JwtUtils.getUsername(token);
                    if (username != null && !username.isBlank()) {
                        return username.trim();
                    }
                } catch (RuntimeException ignored) {
                    // Fallback to verified userId label below.
                }
            }
        }
        return "User-" + userId;
    }
}

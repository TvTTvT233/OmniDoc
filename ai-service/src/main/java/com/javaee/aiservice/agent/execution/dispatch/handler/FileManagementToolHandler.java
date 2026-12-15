package com.javaee.aiservice.agent.execution.dispatch.handler;

import com.javaee.aiservice.agent.execution.model.AgentExecutionRequest;
import com.javaee.aiservice.agent.execution.model.AgentToolResult;
import com.javaee.aiservice.dto.FileDeleteDTO;
import com.javaee.aiservice.dto.FileDownloadDTO;
import com.javaee.aiservice.dto.FileRestoreDTO;
import com.javaee.aiservice.dto.FileVersionDTO;
import com.javaee.aiservice.dto.FileVersionSwitchDTO;
import com.javaee.aiservice.security.RequestUserContext;
import com.javaee.aiservice.service.FileDeleteService;
import com.javaee.aiservice.service.FileDownloadService;
import com.javaee.aiservice.service.FileVersionService;
import com.javaee.aiservice.service.RecycleBinService;
import com.javaee.aiservice.skills.SkillExecutorService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.asString;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.defaultUserBucketName;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.firstNonBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.isBlank;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.requireParam;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.toMap;
import static com.javaee.aiservice.agent.execution.support.AgentValueUtils.valueOrDefault;

/**
 * Handles file management, recycle bin, version switching, legacy {@code text-to-file},
 * and {@code html-ppt-generate} tools.
 */
@Component
public class FileManagementToolHandler implements AgentToolHandler {

    private static final Set<String> SUPPORTED_TOOLS = Set.of(
            "file-download-url",
            "file-delete",
            "file-restore",
            "recycle-list",
            "file-version-list",
            "file-version-switch",
            "text-to-file",
            "html-ppt-generate"
    );

    private final FileDownloadService fileDownloadService;
    private final FileDeleteService fileDeleteService;
    private final FileVersionService fileVersionService;
    private final RecycleBinService recycleBinService;
    private final SkillExecutorService skillExecutorService;
    private final RequestUserContext requestUserContext;
    private final DocumentToolHandler documentToolHandler;

    @Autowired
    public FileManagementToolHandler(
            @Nullable FileDownloadService fileDownloadService,
            @Nullable FileDeleteService fileDeleteService,
            @Nullable FileVersionService fileVersionService,
            @Nullable RecycleBinService recycleBinService,
            @Nullable SkillExecutorService skillExecutorService,
            @Nullable RequestUserContext requestUserContext,
            DocumentToolHandler documentToolHandler
    ) {
        this.fileDownloadService = fileDownloadService;
        this.fileDeleteService = fileDeleteService;
        this.fileVersionService = fileVersionService;
        this.recycleBinService = recycleBinService;
        this.skillExecutorService = skillExecutorService;
        this.requestUserContext = requestUserContext;
        this.documentToolHandler = documentToolHandler;
    }

    @Override
    public Set<String> supportedTools() {
        return SUPPORTED_TOOLS;
    }

    @Override
    public AgentToolResult execute(ToolExecutionContext ctx) {
        Map<String, Object> params = ctx.params();
        AgentExecutionRequest request = ctx.request();
        return switch (ctx.toolName()) {
            case "file-download-url" -> executeFileDownloadUrl(params);
            case "file-delete" -> executeFileDelete(params, request.getUserId());
            case "file-restore" -> executeFileRestore(params);
            case "recycle-list" -> AgentToolResult.success("recycle-list", "回收站查询完成",
                    toMap(recycleBinService.listRecycleBin(asString(params.get("bucketName")), request.getUserId())));
            case "file-version-list" -> executeFileVersionList(params);
            case "file-version-switch" -> executeFileVersionSwitch(params);
            case "text-to-file" -> executeTextToFile(params, request, ctx.context());
            case "html-ppt-generate" -> executeHtmlPpt(params);
            default -> AgentToolResult.error(ctx.toolName(), "未知工具: " + ctx.toolName());
        };
    }

    private AgentToolResult executeFileDownloadUrl(Map<String, Object> params) {
        FileDownloadDTO dto = new FileDownloadDTO();
        dto.setBucketName(asString(params.get("bucketName")));
        dto.setObjectName(requireParam(params, "objectName"));
        dto.setDirectDownload(false);
        return AgentToolResult.success("file-download-url", "下载地址生成完成", toMap(fileDownloadService.getFileUrl(dto)));
    }

    private AgentToolResult executeFileDelete(Map<String, Object> params, String userId) {
        FileDeleteDTO dto = new FileDeleteDTO();
        dto.setBucketName(asString(params.get("bucketName")));
        dto.setObjectName(asString(params.get("objectName")));
        dto.setDocumentId(asString(params.get("documentId")));
        if (isBlank(dto.getObjectName()) && isBlank(dto.getDocumentId())) {
            return AgentToolResult.actionRequired("file-delete", "请提供前端documentId或MinIO对象名称objectName",
                    Map.of("missingParameters", List.of("documentId/objectName")));
        }
        dto.setRequireConfirmation(false);
        dto.setConfirmationToken(null);
        String deleter = "agent-approved:" + valueOrDefault(userId, "agent");
        return AgentToolResult.success("file-delete", "删除请求处理完成", toMap(fileDeleteService.deleteFile(dto, deleter)));
    }

    private AgentToolResult executeFileRestore(Map<String, Object> params) {
        FileRestoreDTO dto = new FileRestoreDTO();
        dto.setRecycleId(requireParam(params, "recycleId"));
        dto.setBucketName(asString(params.get("bucketName")));
        dto.setNewObjectName(asString(params.get("newObjectName")));
        return AgentToolResult.success("file-restore", "文件恢复完成", toMap(fileDeleteService.restoreFile(dto)));
    }

    private AgentToolResult executeFileVersionList(Map<String, Object> params) {
        FileVersionDTO dto = new FileVersionDTO();
        dto.setBucketName(asString(params.get("bucketName")));
        dto.setObjectName(requireParam(params, "objectName"));
        dto.setVersionId(asString(params.get("versionId")));
        return AgentToolResult.success("file-version-list", "文件版本查询完成", toMap(fileVersionService.getVersions(dto)));
    }

    private AgentToolResult executeFileVersionSwitch(Map<String, Object> params) {
        FileVersionSwitchDTO dto = new FileVersionSwitchDTO();
        dto.setBucketName(asString(params.get("bucketName")));
        dto.setObjectName(requireParam(params, "objectName"));
        dto.setTargetVersionId(requireParam(params, "targetVersionId"));
        return AgentToolResult.success("file-version-switch", "文件版本切换完成", toMap(fileVersionService.switchVersion(dto)));
    }

    private AgentToolResult executeHtmlPpt(Map<String, Object> params) {
        Object result = skillExecutorService.executeSkill(
                "HTML PPT Skill",
                firstNonBlank(asString(params.get("outline")), ""),
                firstNonBlank(asString(params.get("theme")), "tokyo-night"),
                firstNonBlank(asString(params.get("title")), "演示文稿"),
                asString(params.get("model"))
        );
        return AgentToolResult.success("html-ppt-generate", "HTML PPT生成完成", toMap(result));
    }

    private AgentToolResult executeTextToFile(Map<String, Object> params,
                                              AgentExecutionRequest request,
                                              Map<String, Object> context) {
        String content = firstNonBlank(asString(params.get("content")), asString(context.get("answer")), asString(context.get("lastAnswer")));
        if (isBlank(content)) {
            return AgentToolResult.error("text-to-file", "缺少要写入的文本内容，请先执行 direct-answer 生成内容");
        }

        String objectName = asString(params.get("objectName"));
        String bucketName = firstNonBlank(asString(params.get("bucketName")),
                defaultUserBucketName(request, context, requestUserContext));
        String contentType = firstNonBlank(asString(params.get("contentType")), "text/plain");
        Map<String, Object> writePayload = documentToolHandler.parseFrontendWritePayload(content);
        String payloadContent = firstNonBlank(asString(writePayload.get("content")), content);

        return documentToolHandler.createFrontendWriteResult(
                "text-to-file",
                payloadContent,
                documentToolHandler.normalizeFrontendWriteMode(firstNonBlank(asString(writePayload.get("writeMode")), asString(params.get("writeMode")))),
                firstNonBlank(asString(params.get("documentId")), asString(context.get("documentId"))),
                bucketName,
                objectName,
                firstNonBlank(asString(writePayload.get("changeLog")), asString(params.get("changeLog")), "AI Agent生成前端文档增量内容"),
                firstNonBlank(asString(params.get("selectionText")), asString(context.get("selectedText"))),
                firstNonBlank(asString(writePayload.get("insertAfterText")), asString(writePayload.get("anchorText")),
                        asString(writePayload.get("insertionAnchor")), asString(params.get("insertAfterText")),
                        asString(context.get("insertAfterText"))),
                contentType
        );
    }
}

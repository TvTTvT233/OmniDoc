package com.javaee.documentservice.collaborate;

import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

/**
 * 轻量级文档协同通知事件（通过 Redis Pub/Sub 跨实例广播并经 SSE 推送给订阅客户端）。
 */
@Data
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class DocumentCollaborationEvent {

    public static final String TYPE_CONNECTED = "CONNECTED";
    public static final String TYPE_VERSION_UPDATED = "VERSION_UPDATED";
    public static final String TYPE_DOCUMENT_DELETED = "DOCUMENT_DELETED";
    public static final String TYPE_PRESENCE_UPDATED = "PRESENCE_UPDATED";
    public static final String TYPE_HEARTBEAT = "HEARTBEAT";

    private String documentId;
    private String eventType;
    private Integer version;
    private String updatedBy;
    private List<OnlineCollaborator> onlineUsers;
    private long timestamp;

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineCollaborator {
        private String userId;
        private String userName;
    }

    public static DocumentCollaborationEvent connected(
            String documentId,
            Integer version,
            List<OnlineCollaborator> onlineUsers,
            long timestamp
    ) {
        return new DocumentCollaborationEvent(
                documentId,
                TYPE_CONNECTED,
                version,
                null,
                onlineUsers,
                timestamp
        );
    }

    public static DocumentCollaborationEvent versionUpdated(
            String documentId,
            Integer version,
            Long updatedBy,
            long timestamp
    ) {
        return new DocumentCollaborationEvent(
                documentId,
                TYPE_VERSION_UPDATED,
                version,
                updatedBy != null ? String.valueOf(updatedBy) : null,
                null,
                timestamp
        );
    }

    public static DocumentCollaborationEvent documentDeleted(
            String documentId,
            Integer version,
            Long updatedBy,
            long timestamp
    ) {
        return new DocumentCollaborationEvent(
                documentId,
                TYPE_DOCUMENT_DELETED,
                version,
                updatedBy != null ? String.valueOf(updatedBy) : null,
                null,
                timestamp
        );
    }

    public static DocumentCollaborationEvent presenceUpdated(
            String documentId,
            String updatedBy,
            List<OnlineCollaborator> onlineUsers,
            long timestamp
    ) {
        return new DocumentCollaborationEvent(
                documentId,
                TYPE_PRESENCE_UPDATED,
                null,
                updatedBy,
                onlineUsers,
                timestamp
        );
    }

    public static DocumentCollaborationEvent heartbeat(
            String documentId,
            List<OnlineCollaborator> onlineUsers,
            long timestamp
    ) {
        return new DocumentCollaborationEvent(
                documentId,
                TYPE_HEARTBEAT,
                null,
                null,
                onlineUsers,
                timestamp
        );
    }
}

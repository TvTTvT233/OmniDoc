package com.javaee.documentservice.collaborate;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.documentservice.collaborate.DocumentCollaborationEvent.OnlineCollaborator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.Message;
import org.springframework.data.redis.connection.MessageListener;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 文档协同事件广播器：
 * 1. 维护当前实例的 SseEmitter 订阅集合；
 * 2. 通过 Redis Pub/Sub 频道 doc:collab:events 实现全副本 Fanout 广播；
 * 3. 提供 TransactionSynchronization.afterCommit 钩子，确保绝不在未提交事务内发通知；
 * 4. 每 20 秒发送 SSE 心跳并刷新 Redis ZSet 在线有效期，无侵入适配网关默认 60 秒超时。
 */
@Component
public class DocumentEventBroadcaster implements MessageListener, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(DocumentEventBroadcaster.class);

    public static final String CHANNEL_NAME = "doc:collab:events";
    public static final long DEFAULT_SSE_TIMEOUT_MS = 300_000L;
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MS = 20_000L;

    private final CollaborateSessionManager sessionManager;
    private final StringRedisTemplate stringRedisTemplate;
    private final ObjectMapper objectMapper;
    private final Supplier<SseEmitter> emitterFactory;
    private final ConcurrentMap<String, CopyOnWriteArrayList<LocalSubscription>> subscribersByDoc =
            new ConcurrentHashMap<>();
    private final ScheduledExecutorService heartbeatScheduler;
    private volatile boolean redisPubSubListenerActive = false;
    private Clock clock;

    @Autowired
    public DocumentEventBroadcaster(
            CollaborateSessionManager sessionManager,
            @Autowired(required = false) StringRedisTemplate stringRedisTemplate,
            ObjectMapper objectMapper,
            @Value("${omnidoc.collab.heartbeat-interval-ms:20000}") long heartbeatIntervalMs,
            @Value("${omnidoc.collab.sse-timeout-ms:300000}") long sseTimeoutMs
    ) {
        this(
                sessionManager,
                stringRedisTemplate,
                objectMapper,
                () -> new SseEmitter(sseTimeoutMs),
                heartbeatIntervalMs,
                Clock.systemUTC()
        );
    }

    public DocumentEventBroadcaster(
            CollaborateSessionManager sessionManager,
            StringRedisTemplate stringRedisTemplate,
            ObjectMapper objectMapper,
            Supplier<SseEmitter> emitterFactory,
            long heartbeatIntervalMs,
            Clock clock
    ) {
        this.sessionManager = Objects.requireNonNull(sessionManager, "sessionManager");
        this.stringRedisTemplate = stringRedisTemplate;
        this.objectMapper = objectMapper != null ? objectMapper : new ObjectMapper();
        this.emitterFactory = emitterFactory != null ? emitterFactory : () -> new SseEmitter(DEFAULT_SSE_TIMEOUT_MS);
        this.clock = clock != null ? clock : Clock.systemUTC();

        if (heartbeatIntervalMs > 0) {
            this.heartbeatScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "doc-collab-sse-heartbeat");
                thread.setDaemon(true);
                return thread;
            });
            this.heartbeatScheduler.scheduleWithFixedDelay(
                    this::sendHeartbeat,
                    heartbeatIntervalMs,
                    heartbeatIntervalMs,
                    TimeUnit.MILLISECONDS
            );
        } else {
            this.heartbeatScheduler = null;
        }
    }

    public void setRedisPubSubListenerActive(boolean active) {
        this.redisPubSubListenerActive = active;
    }

    public void setClock(Clock clock) {
        if (clock != null) {
            this.clock = clock;
        }
    }

    /**
     * 建立文档 SSE 订阅，立即推送初始版本与在线协作者快照，并广播 PRESENCE_UPDATED。
     */
    public SseEmitter subscribe(String documentId, Integer currentVersion, String userId, String userName) {
        SseEmitter emitter = emitterFactory.get();
        LocalSubscription subscription = new LocalSubscription(
                UUID.randomUUID().toString(),
                documentId,
                userId,
                userName,
                emitter
        );

        subscribersByDoc
                .computeIfAbsent(documentId, key -> new CopyOnWriteArrayList<>())
                .add(subscription);

        emitter.onCompletion(() -> cleanupSubscription(subscription, false));
        emitter.onTimeout(() -> cleanupSubscription(subscription, true));
        emitter.onError(ex -> cleanupSubscription(subscription, false));

        List<OnlineCollaborator> onlineUsers = sessionManager.userJoinDocument(documentId, userId, userName);
        long now = clock.millis();

        DocumentCollaborationEvent connectedEvent = DocumentCollaborationEvent.connected(
                documentId,
                currentVersion,
                onlineUsers,
                now
        );
        sendToSubscription(subscription, connectedEvent);

        if (!subscription.closed.get()) {
            publish(DocumentCollaborationEvent.presenceUpdated(documentId, userId, onlineUsers, now));
        }
        return emitter;
    }

    /**
     * 用户主动退出文档协作：关闭本实例对应 SSE 连接、移除 Redis ZSet 在线记录并广播 PRESENCE_UPDATED。
     */
    public void leave(String documentId, String userId) {
        CopyOnWriteArrayList<LocalSubscription> list = subscribersByDoc.get(documentId);
        if (list != null) {
            for (LocalSubscription sub : list) {
                if (Objects.equals(sub.userId, userId) && sub.closed.compareAndSet(false, true)) {
                    list.remove(sub);
                    completeQuietly(sub.emitter);
                }
            }
            if (list.isEmpty()) {
                subscribersByDoc.remove(documentId, list);
            }
        }
        List<OnlineCollaborator> remaining = sessionManager.userLeaveDocument(documentId, userId);
        publish(DocumentCollaborationEvent.presenceUpdated(documentId, userId, remaining, clock.millis()));
    }

    /**
     * 仅在当前 Spring 数据库事务真正提交后才向 Redis Pub/Sub 广播版本变更或删除事件。
     * 若事务回滚或不存在活动事务同步上下文，绝不发出事件。
     */
    public void publishAfterCommit(DocumentCollaborationEvent event) {
        if (event == null || !TransactionSynchronizationManager.isSynchronizationActive()) {
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                publish(event);
            }
        });
    }

    /**
     * 向 Redis Pub/Sub 频道 doc:collab:events 广播协同事件；
     * 若未启用监听容器或 Redis 异常，则自动降级为本实例内存分发。
     */
    public void publish(DocumentCollaborationEvent event) {
        if (event == null || event.getDocumentId() == null) {
            return;
        }
        if (stringRedisTemplate != null) {
            try {
                String payload = objectMapper.writeValueAsString(event);
                stringRedisTemplate.convertAndSend(CHANNEL_NAME, payload);
                if (!redisPubSubListenerActive) {
                    dispatchLocal(event);
                }
                return;
            } catch (Exception ex) {
                log.warn("event=COLLAB_REDIS_PUBLISH_FALLBACK documentId={} eventType={}",
                        event.getDocumentId(), event.getEventType());
            }
        }
        dispatchLocal(event);
    }

    @Override
    public void onMessage(Message message, byte[] pattern) {
        if (message == null || message.getBody().length == 0) {
            return;
        }
        try {
            String raw = new String(message.getBody(), StandardCharsets.UTF_8);
            DocumentCollaborationEvent event = objectMapper.readValue(raw, DocumentCollaborationEvent.class);
            dispatchLocal(event);
        } catch (Exception ex) {
            log.warn("event=COLLAB_PUBSUB_MESSAGE_INVALID reason=DESERIALIZE_FAILED");
        }
    }

    /**
     * 将协同事件推送给当前实例上订阅了该 documentId 的所有活跃 SseEmitter。
     */
    public void dispatchLocal(DocumentCollaborationEvent event) {
        if (event == null || event.getDocumentId() == null) {
            return;
        }
        CopyOnWriteArrayList<LocalSubscription> list = subscribersByDoc.get(event.getDocumentId());
        if (list == null || list.isEmpty()) {
            return;
        }
        for (LocalSubscription sub : list) {
            sendToSubscription(sub, event);
        }
    }

    /**
     * 20 秒周期心跳：刷新当前实例活跃订阅者在 Redis ZSet 中的过期时间并发送 SSE 保活帧。
     */
    public void sendHeartbeat() {
        for (var entry : subscribersByDoc.entrySet()) {
            String documentId = entry.getKey();
            CopyOnWriteArrayList<LocalSubscription> list = entry.getValue();
            if (list == null || list.isEmpty()) {
                subscribersByDoc.remove(documentId, list);
                continue;
            }

            for (LocalSubscription sub : list) {
                if (!sub.closed.get()) {
                    sessionManager.refreshUserPresence(documentId, sub.userId, sub.userName);
                }
            }

            List<OnlineCollaborator> onlineUsers = sessionManager.getOnlineCollaborators(documentId);
            DocumentCollaborationEvent heartbeat = DocumentCollaborationEvent.heartbeat(
                    documentId,
                    onlineUsers,
                    clock.millis()
            );

            for (LocalSubscription sub : list) {
                sendToSubscription(sub, heartbeat);
            }
        }
    }

    public int getLocalSubscriberCount(String documentId) {
        CopyOnWriteArrayList<LocalSubscription> list = subscribersByDoc.get(documentId);
        return list == null ? 0 : list.size();
    }

    private void sendToSubscription(LocalSubscription sub, DocumentCollaborationEvent event) {
        if (sub.closed.get()) {
            return;
        }
        try {
            String payload = objectMapper.writeValueAsString(event);
            sub.emitter.send(SseEmitter.event()
                    .name(event.getEventType())
                    .data(payload));
        } catch (Exception ex) {
            cleanupSubscription(sub, true);
        }
    }

    private void cleanupSubscription(LocalSubscription sub, boolean completeEmitter) {
        if (!sub.closed.compareAndSet(false, true)) {
            return;
        }
        CopyOnWriteArrayList<LocalSubscription> list = subscribersByDoc.get(sub.documentId);
        if (list != null) {
            list.remove(sub);
            if (list.isEmpty()) {
                subscribersByDoc.remove(sub.documentId, list);
            }
        }
        if (completeEmitter) {
            completeQuietly(sub.emitter);
        }
        if (!hasActiveLocalSubscription(sub.documentId, sub.userId)) {
            List<OnlineCollaborator> remaining = sessionManager.userLeaveDocument(sub.documentId, sub.userId);
            publish(DocumentCollaborationEvent.presenceUpdated(
                    sub.documentId,
                    sub.userId,
                    remaining,
                    clock.millis()
            ));
        }
    }

    private boolean hasActiveLocalSubscription(String documentId, String userId) {
        CopyOnWriteArrayList<LocalSubscription> list = subscribersByDoc.get(documentId);
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (LocalSubscription item : list) {
            if (!item.closed.get() && Objects.equals(item.userId, userId)) {
                return true;
            }
        }
        return false;
    }

    private static void completeQuietly(SseEmitter emitter) {
        try {
            emitter.complete();
        } catch (Exception ignored) {
            // Ignore broken pipe or already-completed emitter state.
        }
    }

    @Override
    public void destroy() {
        if (heartbeatScheduler != null) {
            heartbeatScheduler.shutdownNow();
        }
        for (CopyOnWriteArrayList<LocalSubscription> list : subscribersByDoc.values()) {
            for (LocalSubscription sub : list) {
                if (sub.closed.compareAndSet(false, true)) {
                    completeQuietly(sub.emitter);
                }
            }
        }
        subscribersByDoc.clear();
    }

    static final class LocalSubscription {
        final String id;
        final String documentId;
        final String userId;
        final String userName;
        final SseEmitter emitter;
        final AtomicBoolean closed = new AtomicBoolean(false);

        LocalSubscription(String id, String documentId, String userId, String userName, SseEmitter emitter) {
            this.id = id;
            this.documentId = documentId;
            this.userId = userId;
            this.userName = userName;
            this.emitter = emitter;
        }
    }

    @Configuration
    @ConditionalOnBean(RedisConnectionFactory.class)
    @ConditionalOnProperty(
            name = "omnidoc.collab.redis-listener.enabled",
            havingValue = "true",
            matchIfMissing = true
    )
    static class CollaborationRedisPubSubConfig {

        @Bean
        public RedisMessageListenerContainer collaborationRedisMessageListenerContainer(
                RedisConnectionFactory connectionFactory,
                DocumentEventBroadcaster broadcaster
        ) {
            RedisMessageListenerContainer container = new RedisMessageListenerContainer();
            container.setConnectionFactory(connectionFactory);
            container.addMessageListener(broadcaster, new ChannelTopic(CHANNEL_NAME));
            container.setErrorHandler(t -> log.warn("event=COLLAB_REDIS_LISTENER_FAULT reason=SUBSCRIPTION_ERROR"));
            broadcaster.setRedisPubSubListenerActive(true);
            return container;
        }
    }
}

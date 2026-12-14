package com.javaee.documentservice.collaborate;

import com.javaee.documentservice.collaborate.DocumentCollaborationEvent.OnlineCollaborator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 基于 Redis ZSet 的跨实例权威在线协作者状态管理。
 * Key: collaborate:presence:{documentId}
 * Member: {userId}:{userName}
 * Score: 过期时间戳（毫秒），配合 Key 级 TTL 兜底，彻底消除单机本地 Map 不一致。
 */
@Component
public class CollaborateSessionManager {

    private static final Logger log = LoggerFactory.getLogger(CollaborateSessionManager.class);

    public static final String PRESENCE_KEY_PREFIX = "collaborate:presence:";
    public static final long DEFAULT_PRESENCE_TTL_MS = 75_000L;
    private static final Duration KEY_EXPIRE_TTL = Duration.ofMinutes(5);

    private final StringRedisTemplate stringRedisTemplate;
    private final long presenceTtlMillis;
    private Clock clock;

    @Autowired
    public CollaborateSessionManager(@Autowired(required = false) StringRedisTemplate stringRedisTemplate) {
        this(stringRedisTemplate, DEFAULT_PRESENCE_TTL_MS, Clock.systemUTC());
    }

    public CollaborateSessionManager(
            StringRedisTemplate stringRedisTemplate,
            long presenceTtlMillis,
            Clock clock
    ) {
        this.stringRedisTemplate = stringRedisTemplate;
        this.presenceTtlMillis = presenceTtlMillis > 0 ? presenceTtlMillis : DEFAULT_PRESENCE_TTL_MS;
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public void setClock(Clock clock) {
        if (clock != null) {
            this.clock = clock;
        }
    }

    public List<OnlineCollaborator> userJoinDocument(String documentId, String userId, String userName) {
        if (isBlank(documentId) || isBlank(userId)) {
            return Collections.emptyList();
        }
        String safeUserId = sanitizeId(userId);
        String safeUserName = sanitizeUserName(userName, safeUserId);
        if (stringRedisTemplate == null) {
            return List.of(new OnlineCollaborator(safeUserId, safeUserName));
        }

        String key = PRESENCE_KEY_PREFIX + documentId;
        String member = encodeMember(safeUserId, safeUserName);
        long now = clock.millis();
        double expireAt = (double) (now + presenceTtlMillis);

        try {
            ZSetOperations<String, String> zset = stringRedisTemplate.opsForZSet();
            zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (double) now);

            Set<String> existing = zset.range(key, 0, -1);
            if (existing != null) {
                String prefix = safeUserId + ":";
                for (String item : existing) {
                    if (item != null && item.startsWith(prefix) && !item.equals(member)) {
                        zset.remove(key, item);
                    }
                }
            }

            zset.add(key, member, expireAt);
            stringRedisTemplate.expire(key, KEY_EXPIRE_TTL);
            return readActiveFromZSet(zset, key);
        } catch (RuntimeException ex) {
            log.warn("event=COLLAB_PRESENCE_JOIN_DEGRADED documentId={} userId={}", documentId, safeUserId);
            return List.of(new OnlineCollaborator(safeUserId, safeUserName));
        }
    }

    public List<OnlineCollaborator> refreshUserPresence(String documentId, String userId, String userName) {
        return userJoinDocument(documentId, userId, userName);
    }

    public List<OnlineCollaborator> userLeaveDocument(String documentId, String userId) {
        if (isBlank(documentId) || isBlank(userId) || stringRedisTemplate == null) {
            return Collections.emptyList();
        }
        String safeUserId = sanitizeId(userId);
        String key = PRESENCE_KEY_PREFIX + documentId;
        long now = clock.millis();

        try {
            ZSetOperations<String, String> zset = stringRedisTemplate.opsForZSet();
            zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (double) now);

            Set<String> existing = zset.range(key, 0, -1);
            if (existing != null && !existing.isEmpty()) {
                String prefix = safeUserId + ":";
                List<Object> toRemove = new ArrayList<>();
                for (String item : existing) {
                    if (item != null && item.startsWith(prefix)) {
                        toRemove.add(item);
                    }
                }
                if (!toRemove.isEmpty()) {
                    zset.remove(key, toRemove.toArray());
                }
            }

            List<OnlineCollaborator> remaining = readActiveFromZSet(zset, key);
            if (remaining.isEmpty()) {
                stringRedisTemplate.delete(key);
            } else {
                stringRedisTemplate.expire(key, KEY_EXPIRE_TTL);
            }
            return remaining;
        } catch (RuntimeException ex) {
            log.warn("event=COLLAB_PRESENCE_LEAVE_DEGRADED documentId={} userId={}", documentId, safeUserId);
            return Collections.emptyList();
        }
    }

    public List<OnlineCollaborator> getOnlineCollaborators(String documentId) {
        if (isBlank(documentId) || stringRedisTemplate == null) {
            return Collections.emptyList();
        }
        String key = PRESENCE_KEY_PREFIX + documentId;
        long now = clock.millis();

        try {
            ZSetOperations<String, String> zset = stringRedisTemplate.opsForZSet();
            zset.removeRangeByScore(key, Double.NEGATIVE_INFINITY, (double) now);
            return readActiveFromZSet(zset, key);
        } catch (RuntimeException ex) {
            log.warn("event=COLLAB_PRESENCE_QUERY_DEGRADED documentId={}", documentId);
            return Collections.emptyList();
        }
    }

    public Set<String> getDocumentOnlineUsers(String documentId) {
        List<OnlineCollaborator> collaborators = getOnlineCollaborators(documentId);
        if (collaborators.isEmpty()) {
            return Collections.emptySet();
        }
        Set<String> ids = new LinkedHashSet<>();
        for (OnlineCollaborator collaborator : collaborators) {
            ids.add(collaborator.getUserId());
        }
        return Collections.unmodifiableSet(ids);
    }

    public int getOnlineUserCount(String documentId) {
        return getOnlineCollaborators(documentId).size();
    }

    private List<OnlineCollaborator> readActiveFromZSet(ZSetOperations<String, String> zset, String key) {
        Set<String> activeMembers = zset.range(key, 0, -1);
        if (activeMembers == null || activeMembers.isEmpty()) {
            return Collections.emptyList();
        }
        Map<String, OnlineCollaborator> deduplicated = new LinkedHashMap<>();
        for (String raw : activeMembers) {
            OnlineCollaborator parsed = decodeMember(raw);
            if (parsed != null) {
                deduplicated.put(parsed.getUserId(), parsed);
            }
        }
        return List.copyOf(deduplicated.values());
    }

    static String encodeMember(String userId, String userName) {
        return userId + ":" + userName;
    }

    static OnlineCollaborator decodeMember(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        int sep = raw.indexOf(':');
        if (sep <= 0) {
            String trimmed = raw.trim();
            return new OnlineCollaborator(trimmed, "User-" + trimmed);
        }
        String uid = raw.substring(0, sep).trim();
        String uname = raw.substring(sep + 1).trim();
        if (uid.isEmpty()) {
            return null;
        }
        return new OnlineCollaborator(uid, uname.isEmpty() ? "User-" + uid : uname);
    }

    private static String sanitizeId(String userId) {
        return userId.trim().replace(":", "_").replaceAll("[\\r\\n]", "");
    }

    private static String sanitizeUserName(String userName, String fallbackUserId) {
        if (userName == null || userName.isBlank()) {
            return "User-" + fallbackUserId;
        }
        String cleaned = userName.replaceAll("[\\r\\n]", "").trim();
        return cleaned.isEmpty() ? "User-" + fallbackUserId : cleaned;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

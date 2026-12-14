package com.javaee.gateway.filter;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;

/**
 * Reactive Redis + Lua 令牌桶全局限流过滤器
 * <p>
 * 执行顺序位于 {@link AuthGlobalFilter}（-100）之后：
 * 1. 已认证请求按 {@code user:{userId}} 独立限流；
 * 2. 未认证白名单请求（登录/注册/刷新）按客户端 IP {@code ip:{clientIp}} 独立限流；
 * 3. 超限返回 429 Too Many Requests 与 X-RateLimit-Remaining: 0；
 * 4. Redis 超时或连接异常时自动 Fail-Open 降级放行并记录 WARN 日志。
 */
@Slf4j
@Component
public class RateLimitGlobalFilter implements GlobalFilter, Ordered {

    public static final String HEADER_RATE_LIMIT_REMAINING = "X-RateLimit-Remaining";

    private static final Duration REDIS_SCRIPT_TIMEOUT = Duration.ofSeconds(2);
    private static final long FALLBACK_OPEN_SENTINEL = Long.MAX_VALUE;

    /**
     * 原子令牌桶 Lua 脚本：
     * 返回值 >= 0 表示放行且为扣减后的剩余整数令牌数；返回值 -1 表示超限拒绝。
     */
    static final String TOKEN_BUCKET_LUA = """
            local key = KEYS[1]
            local rate = tonumber(ARGV[1])
            local burst = tonumber(ARGV[2])
            local now = tonumber(ARGV[3])
            local requested = tonumber(ARGV[4])

            local data = redis.call('HMGET', key, 'tokens', 'ts')
            local tokens = tonumber(data[1])
            local last_ts = tonumber(data[2])

            if tokens == nil or last_ts == nil then
                tokens = burst
                last_ts = now
            else
                local elapsed_ms = math.max(0, now - last_ts)
                local refill = (elapsed_ms / 1000.0) * rate
                tokens = math.min(burst, tokens + refill)
                last_ts = now
            end

            local allowed_remaining = -1
            if tokens >= requested then
                tokens = tokens - requested
                allowed_remaining = math.floor(tokens)
            end

            local ttl_ms = math.max(60000, math.ceil((burst / math.max(1, rate)) * 2000))
            redis.call('HMSET', key, 'tokens', tostring(tokens), 'ts', tostring(last_ts))
            redis.call('PEXPIRE', key, ttl_ms)

            return allowed_remaining
            """;

    static final RedisScript<Long> TOKEN_BUCKET_SCRIPT = new DefaultRedisScript<>(TOKEN_BUCKET_LUA, Long.class);

    private final ReactiveStringRedisTemplate redisTemplate;
    private final boolean enabled;
    private final String redisKeyPrefix;
    private final int defaultRate;
    private final int defaultBurst;
    private final boolean trustForwardedHeaders;

    @Autowired
    public RateLimitGlobalFilter(
            @Nullable ReactiveStringRedisTemplate redisTemplate,
            @Value("${custom.rate-limit.enable:true}") boolean enabled,
            @Value("${custom.rate-limit.redis-key-prefix:gateway:rate-limit}") String redisKeyPrefix,
            @Value("${custom.rate-limit.default-rate:100}") int defaultRate,
            @Value("${custom.rate-limit.default-burst:200}") int defaultBurst,
            @Value("${custom.rate-limit.trust-forwarded-headers:false}") boolean trustForwardedHeaders) {
        this.redisTemplate = redisTemplate;
        this.enabled = enabled;
        this.redisKeyPrefix = (redisKeyPrefix == null || redisKeyPrefix.isBlank())
                ? "gateway:rate-limit"
                : redisKeyPrefix.trim();
        this.defaultRate = Math.max(1, defaultRate);
        this.defaultBurst = Math.max(1, defaultBurst);
        this.trustForwardedHeaders = trustForwardedHeaders;
    }

    public RateLimitGlobalFilter(
            @Nullable ReactiveStringRedisTemplate redisTemplate,
            boolean enabled,
            String redisKeyPrefix,
            int defaultRate,
            int defaultBurst) {
        this(redisTemplate, enabled, redisKeyPrefix, defaultRate, defaultBurst, false);
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        ServerHttpRequest request = exchange.getRequest();
        if (!enabled || redisTemplate == null || HttpMethod.OPTIONS.equals(request.getMethod())) {
            return chain.filter(exchange);
        }

        String subject = resolveSubject(exchange);
        String redisKey = redisKeyPrefix + ":" + subject;
        String method = request.getMethod() != null ? request.getMethod().name() : "UNKNOWN";
        String path = request.getPath().value();

        List<String> args = List.of(
                String.valueOf(defaultRate),
                String.valueOf(defaultBurst),
                String.valueOf(System.currentTimeMillis()),
                "1"
        );

        Mono<Long> acquireToken = Mono.defer(() -> redisTemplate.execute(TOKEN_BUCKET_SCRIPT, List.of(redisKey), args).next())
                .timeout(REDIS_SCRIPT_TIMEOUT)
                .defaultIfEmpty(FALLBACK_OPEN_SENTINEL)
                .onErrorResume(ex -> {
                    log.warn("event=GATEWAY_RATE_LIMIT_FALLBACK_OPEN subject={} method={} path={} reason={}",
                            subject, method, path, ex.getClass().getSimpleName());
                    return Mono.just(FALLBACK_OPEN_SENTINEL);
                });

        return acquireToken.flatMap(remaining -> {
            if (remaining < 0) {
                log.warn("event=GATEWAY_RATE_LIMITED subject={} method={} path={}", subject, method, path);
                ServerHttpResponse response = exchange.getResponse();
                response.setStatusCode(HttpStatus.TOO_MANY_REQUESTS);
                response.getHeaders().set(HEADER_RATE_LIMIT_REMAINING, "0");
                return response.setComplete();
            }
            if (remaining != FALLBACK_OPEN_SENTINEL) {
                exchange.getResponse().getHeaders().set(HEADER_RATE_LIMIT_REMAINING, String.valueOf(remaining));
            }
            return chain.filter(exchange);
        });
    }

    String resolveSubject(ServerWebExchange exchange) {
        Object attrUserId = exchange.getAttribute(AuthGlobalFilter.ATTR_AUTHENTICATED_USER_ID);
        if (attrUserId instanceof String userId && !userId.isBlank()) {
            return "user:" + userId;
        }
        String headerUserId = exchange.getRequest().getHeaders().getFirst(AuthGlobalFilter.HEADER_USER_ID);
        if (headerUserId != null && !headerUserId.isBlank()) {
            return "user:" + headerUserId.trim();
        }
        return "ip:" + resolveClientIp(exchange.getRequest());
    }

    private String resolveClientIp(ServerHttpRequest request) {
        if (trustForwardedHeaders) {
            String forwarded = extractForwardedIp(request);
            if (forwarded != null) {
                return forwarded;
            }
        }
        InetSocketAddress remoteAddress = request.getRemoteAddress();
        if (remoteAddress != null) {
            InetAddress address = remoteAddress.getAddress();
            if (address != null && address.getHostAddress() != null && !address.getHostAddress().isBlank()) {
                return address.getHostAddress();
            }
            if (remoteAddress.getHostString() != null && !remoteAddress.getHostString().isBlank()) {
                return remoteAddress.getHostString();
            }
        }
        String forwarded = extractForwardedIp(request);
        return forwarded != null ? forwarded : "unknown";
    }

    @Nullable
    private static String extractForwardedIp(ServerHttpRequest request) {
        String xff = request.getHeaders().getFirst("X-Forwarded-For");
        if (xff != null && !xff.isBlank()) {
            String first = xff.split(",")[0].trim();
            if (!first.isEmpty()) {
                return first;
            }
        }
        String realIp = request.getHeaders().getFirst("X-Real-IP");
        if (realIp != null && !realIp.isBlank()) {
            return realIp.trim();
        }
        return null;
    }

    @Override
    public int getOrder() {
        return -50;
    }
}

package com.javaee.gateway.filter;

import com.javaee.common.constant.CommonConstant;
import com.javaee.common.utils.JwtUtils;
import io.jsonwebtoken.Claims;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cloud.gateway.filter.GatewayFilterChain;
import org.springframework.cloud.gateway.filter.GlobalFilter;
import org.springframework.core.Ordered;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;

/**
 * JWT鉴权全局过滤器（非阻塞 SLF4J 日志 + 请求头清洗 + 精确白名单 + 单次验签 + Redis 黑名单校验）
 */
@Slf4j
@Component
public class AuthGlobalFilter implements GlobalFilter, Ordered {

    public static final String HEADER_USER_ID = "X-User-Id";
    public static final String HEADER_USERNAME = "X-Username";
    public static final String HEADER_ROLE = "X-Role";
    public static final String ATTR_AUTHENTICATED_USER_ID = AuthGlobalFilter.class.getName() + ".authenticatedUserId";

    private static final Duration REDIS_CHECK_TIMEOUT = Duration.ofSeconds(2);

    // 精确免认证白名单（仅允许 POST 访问登录、注册、刷新令牌）
    private static final Set<String> WHITE_LIST_POST_PATHS = Set.of(
            "/api/users/login",
            "/api/users/register",
            "/api/users/refresh"
    );

    private final ReactiveStringRedisTemplate redisTemplate;

    public AuthGlobalFilter() {
        this(null);
    }

    @Autowired
    public AuthGlobalFilter(@Nullable ReactiveStringRedisTemplate redisTemplate) {
        this.redisTemplate = redisTemplate;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, GatewayFilterChain chain) {
        long startNanos = System.nanoTime();

        // 第一步（含白名单与预检请求）：强制剥离一切外部伪造的内部身份头
        ServerHttpRequest sanitizedRequest = exchange.getRequest().mutate()
                .headers(httpHeaders -> {
                    httpHeaders.remove(HEADER_USER_ID);
                    httpHeaders.remove(HEADER_USERNAME);
                    httpHeaders.remove(HEADER_ROLE);
                })
                .build();
        ServerWebExchange sanitizedExchange = exchange.mutate().request(sanitizedRequest).build();

        HttpMethod httpMethod = sanitizedRequest.getMethod();
        String method = httpMethod != null ? httpMethod.name() : "UNKNOWN";
        String path = sanitizedRequest.getPath().value();

        // CORS 预检请求直接放行
        if (HttpMethod.OPTIONS.equals(httpMethod)) {
            return chain.filter(sanitizedExchange)
                    .doFinally(signal -> logRequest(method, path, null, sanitizedExchange, startNanos));
        }

        // 精确白名单检查
        if (isWhiteList(httpMethod, path)) {
            return chain.filter(sanitizedExchange)
                    .doFinally(signal -> logRequest(method, path, null, sanitizedExchange, startNanos));
        }

        // 提取 Bearer 令牌
        String authHeader = sanitizedRequest.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        if (authHeader == null || !authHeader.startsWith(CommonConstant.TOKEN_PREFIX)) {
            log.warn("event=GATEWAY_AUTH_REJECTED reason=MISSING_BEARER method={} path={} costMs={}",
                    method, path, elapsedMs(startNanos));
            return unauthorized(sanitizedExchange);
        }

        String token = authHeader.substring(CommonConstant.TOKEN_PREFIX.length()).trim();
        if (token.isEmpty()) {
            log.warn("event=GATEWAY_AUTH_REJECTED reason=EMPTY_BEARER method={} path={} costMs={}",
                    method, path, elapsedMs(startNanos));
            return unauthorized(sanitizedExchange);
        }

        // 单次 HMAC 验签并强校验 typ == "access"
        final Claims claims;
        try {
            claims = JwtUtils.parseAccessToken(token);
        } catch (Exception e) {
            log.warn("event=GATEWAY_AUTH_REJECTED reason=INVALID_OR_NON_ACCESS_TOKEN method={} path={} costMs={}",
                    method, path, elapsedMs(startNanos));
            return unauthorized(sanitizedExchange);
        }

        Long userId = claims.get(CommonConstant.TOKEN_CLAIM_USER_ID, Long.class);
        if (userId == null) {
            log.warn("event=GATEWAY_AUTH_REJECTED reason=MISSING_USER_ID method={} path={} costMs={}",
                    method, path, elapsedMs(startNanos));
            return unauthorized(sanitizedExchange);
        }
        String username = claims.get(CommonConstant.TOKEN_CLAIM_USERNAME, String.class);
        String role = claims.get(CommonConstant.TOKEN_CLAIM_ROLE, String.class);
        String jti = claims.get(CommonConstant.TOKEN_CLAIM_JTI, String.class);

        // 非阻塞检查 Redis 登出黑名单
        return isBlacklisted(jti, method, path, userId)
                .flatMap(blacklisted -> {
                    if (Boolean.TRUE.equals(blacklisted)) {
                        log.warn("event=GATEWAY_AUTH_REJECTED reason=TOKEN_BLACKLISTED method={} path={} userId={} costMs={}",
                                method, path, userId, elapsedMs(startNanos));
                        return unauthorized(sanitizedExchange);
                    }

                    String userIdStr = userId.toString();
                    ServerHttpRequest authenticatedRequest = sanitizedRequest.mutate()
                            .headers(httpHeaders -> {
                                httpHeaders.set(HEADER_USER_ID, userIdStr);
                                if (username != null && !username.isBlank()) {
                                    httpHeaders.set(HEADER_USERNAME, username);
                                }
                                if (role != null && !role.isBlank()) {
                                    httpHeaders.set(HEADER_ROLE, role);
                                }
                            })
                            .build();

                    ServerWebExchange authenticatedExchange = sanitizedExchange.mutate()
                            .request(authenticatedRequest)
                            .build();
                    authenticatedExchange.getAttributes().put(ATTR_AUTHENTICATED_USER_ID, userIdStr);

                    return chain.filter(authenticatedExchange)
                            .doFinally(signal -> logRequest(method, path, userIdStr, authenticatedExchange, startNanos));
                });
    }

    private Mono<Boolean> isBlacklisted(@Nullable String jti, String method, String path, Long userId) {
        if (redisTemplate == null || jti == null || jti.isBlank()) {
            return Mono.just(false);
        }
        String blacklistKey = CommonConstant.REDIS_AUTH_BLACKLIST_PREFIX + jti;
        return Mono.defer(() -> redisTemplate.hasKey(blacklistKey))
                .timeout(REDIS_CHECK_TIMEOUT)
                .defaultIfEmpty(false)
                .onErrorResume(ex -> {
                    log.warn("event=GATEWAY_BLACKLIST_CHECK_DEGRADED method={} path={} userId={} reason={}",
                            method, path, userId, ex.getClass().getSimpleName());
                    return Mono.just(false);
                });
    }

    private boolean isWhiteList(@Nullable HttpMethod method, String path) {
        return HttpMethod.POST.equals(method) && WHITE_LIST_POST_PATHS.contains(path);
    }

    private void logRequest(String method, String path, @Nullable String userId,
                            ServerWebExchange exchange, long startNanos) {
        var statusCode = exchange.getResponse().getStatusCode();
        int status = statusCode != null ? statusCode.value() : 200;
        log.info("event=GATEWAY_REQUEST method={} path={} userId={} status={} costMs={}",
                method, path, userId != null ? userId : "anonymous", status, elapsedMs(startNanos));
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    @Override
    public int getOrder() {
        return -100;
    }

    /**
     * 返回未授权响应（严格保留 Review M0 4 字段 JSON 契约与其他路径空响应体契约）
     */
    private Mono<Void> unauthorized(ServerWebExchange exchange) {
        ServerHttpResponse response = exchange.getResponse();
        response.setStatusCode(HttpStatus.UNAUTHORIZED);
        String path = exchange.getRequest().getPath().value();
        if (path.equals("/api/review-m0") || path.startsWith("/api/review-m0/")) {
            response.getHeaders().setContentType(MediaType.APPLICATION_JSON);
            String body = "{\"errorCode\":\"AUTHENTICATION_REQUIRED\","
                    + "\"message\":\"Authentication is required\","
                    + "\"requestId\":\"" + UUID.randomUUID() + "\",\"details\":{}}";
            return response.writeWith(Mono.just(response.bufferFactory()
                    .wrap(body.getBytes(StandardCharsets.UTF_8))));
        }
        return response.setComplete();
    }
}

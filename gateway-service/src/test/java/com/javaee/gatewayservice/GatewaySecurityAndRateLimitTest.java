package com.javaee.gatewayservice;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.javaee.common.constant.CommonConstant;
import com.javaee.common.utils.JwtUtils;
import com.javaee.gateway.filter.AuthGlobalFilter;
import com.javaee.gateway.filter.RateLimitGlobalFilter;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class GatewaySecurityAndRateLimitTest {

    @Test
    void unauthenticatedUserInfoLookupAndLogoutEndpointsReturn401() {
        var filter = new AuthGlobalFilter();

        for (MockServerHttpRequest request : List.of(
                MockServerHttpRequest.get("/api/users/1").build(),
                MockServerHttpRequest.get("/api/users/lookup?username=alice").build(),
                MockServerHttpRequest.post("/api/users/logout").build(),
                MockServerHttpRequest.get("/api/users/login").build()
        )) {
            var exchange = MockServerWebExchange.from(request);
            var forwarded = new AtomicBoolean(false);
            filter.filter(exchange, ex -> {
                forwarded.set(true);
                return Mono.empty();
            }).block();

            assertFalse(forwarded.get(), "Should reject unauthenticated " + request.getMethod() + " " + request.getPath());
            assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
            assertEquals("", exchange.getResponse().getBodyAsString().block());
        }
    }

    @Test
    void whitelistAndOptionsRequestsPassAndStripSpoofedIdentityHeaders() {
        var filter = new AuthGlobalFilter();

        for (MockServerHttpRequest request : List.of(
                MockServerHttpRequest.post("/api/users/login")
                        .header("X-User-Id", "1")
                        .header("X-Username", "admin")
                        .header("X-Role", "ADMIN")
                        .build(),
                MockServerHttpRequest.post("/api/users/register")
                        .header("X-User-Id", "1")
                        .build(),
                MockServerHttpRequest.post("/api/users/refresh")
                        .header("X-User-Id", "1")
                        .build(),
                MockServerHttpRequest.options("/api/documents/10")
                        .header("X-User-Id", "1")
                        .header("X-Role", "ADMIN")
                        .build()
        )) {
            var exchange = MockServerWebExchange.from(request);
            var captured = new AtomicReference<ServerWebExchange>();
            filter.filter(exchange, ex -> {
                captured.set(ex);
                return Mono.empty();
            }).block();

            assertNotNull(captured.get(), "Expected request to pass: " + request.getMethod() + " " + request.getPath());
            HttpHeaders downstreamHeaders = captured.get().getRequest().getHeaders();
            assertNull(downstreamHeaders.getFirst("X-User-Id"));
            assertNull(downstreamHeaders.getFirst("X-Username"));
            assertNull(downstreamHeaders.getFirst("X-Role"));
        }
    }

    @Test
    void authenticatedRequestOverwritesSpoofedHeadersWithVerifiedAccessTokenClaims() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.hasKey(anyString())).thenReturn(Mono.just(false));

        var filter = new AuthGlobalFilter(redis);
        String accessToken = JwtUtils.generateToken(42L, "real_student", "USER");

        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/users/42")
                .header(HttpHeaders.AUTHORIZATION, CommonConstant.TOKEN_PREFIX + accessToken)
                .header("X-User-Id", "1")
                .header("X-Username", "spoofed_admin")
                .header("X-Role", "ADMIN")
                .build());

        var captured = new AtomicReference<ServerWebExchange>();
        filter.filter(exchange, ex -> {
            captured.set(ex);
            return Mono.empty();
        }).block();

        assertNotNull(captured.get());
        HttpHeaders downstreamHeaders = captured.get().getRequest().getHeaders();
        assertEquals(List.of("42"), downstreamHeaders.get("X-User-Id"));
        assertEquals(List.of("real_student"), downstreamHeaders.get("X-Username"));
        assertEquals(List.of("USER"), downstreamHeaders.get("X-Role"));
    }

    @Test
    void refreshTokenCannotAccessProtectedEndpointsAndPreserves401Contracts() throws Exception {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        var filter = new AuthGlobalFilter(redis);
        String refreshToken = JwtUtils.generateRefreshToken(42L);

        // 1. Standard route returns 401 with empty body
        var docExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/documents/1")
                .header(HttpHeaders.AUTHORIZATION, CommonConstant.TOKEN_PREFIX + refreshToken)
                .build());
        var docForwarded = new AtomicBoolean(false);
        filter.filter(docExchange, ex -> {
            docForwarded.set(true);
            return Mono.empty();
        }).block();
        assertFalse(docForwarded.get());
        assertEquals(HttpStatus.UNAUTHORIZED, docExchange.getResponse().getStatusCode());
        assertEquals("", docExchange.getResponse().getBodyAsString().block());

        // 2. Review M0 route returns 401 with frozen 4-field JSON envelope
        var reviewExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/review-m0/cases")
                .header(HttpHeaders.AUTHORIZATION, CommonConstant.TOKEN_PREFIX + refreshToken)
                .build());
        var reviewForwarded = new AtomicBoolean(false);
        filter.filter(reviewExchange, ex -> {
            reviewForwarded.set(true);
            return Mono.empty();
        }).block();
        assertFalse(reviewForwarded.get());
        assertEquals(HttpStatus.UNAUTHORIZED, reviewExchange.getResponse().getStatusCode());
        var body = new ObjectMapper().readTree(reviewExchange.getResponse().getBodyAsString().block());
        assertEquals(4, body.size());
        assertEquals("AUTHENTICATION_REQUIRED", body.get("errorCode").asText());
    }

    @Test
    void blacklistedAccessTokenIsImmediatelyRejectedWith401AfterLogout() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        String accessToken = JwtUtils.generateToken(77L, "logged_out_user", "USER");
        String jti = JwtUtils.getJti(accessToken);
        when(redis.hasKey(CommonConstant.REDIS_AUTH_BLACKLIST_PREFIX + jti)).thenReturn(Mono.just(true));

        var filter = new AuthGlobalFilter(redis);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/users/77")
                .header(HttpHeaders.AUTHORIZATION, CommonConstant.TOKEN_PREFIX + accessToken)
                .build());

        var forwarded = new AtomicBoolean(false);
        filter.filter(exchange, ex -> {
            forwarded.set(true);
            return Mono.empty();
        }).block();

        assertFalse(forwarded.get());
        assertEquals(HttpStatus.UNAUTHORIZED, exchange.getResponse().getStatusCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rateLimitEnforcesTokenBucketByUserAndByClientIpAndPreventsSpoofedHeaderBypass() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        Map<String, AtomicInteger> buckets = new ConcurrentHashMap<>();

        when(redis.hasKey(anyString())).thenReturn(Mono.just(false));
        when(redis.execute(any(RedisScript.class), anyList(), anyList())).thenAnswer(invocation -> {
            List<String> keys = invocation.getArgument(1);
            List<String> args = invocation.getArgument(2);
            String key = keys.get(0);
            int burst = Integer.parseInt(args.get(1));
            AtomicInteger remaining = buckets.computeIfAbsent(key, ignored -> new AtomicInteger(burst));
            int after = remaining.decrementAndGet();
            return Flux.just(after >= 0 ? (long) after : -1L);
        });

        var authFilter = new AuthGlobalFilter(redis);
        var rateLimitFilter = new RateLimitGlobalFilter(redis, true, "gateway:rate-limit", 1, 2);

        // 1. Unauthenticated login brute-force attempt with spoofed X-User-Id is bucketed by ip:10.10.0.5 (burst = 2)
        for (int attempt = 1; attempt <= 3; attempt++) {
            var loginExchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/users/login")
                    .remoteAddress(new InetSocketAddress("10.10.0.5", 54321))
                    .header("X-User-Id", String.valueOf(attempt * 100))
                    .build());
            var forwarded = new AtomicBoolean(false);
            authFilter.filter(loginExchange, afterAuth ->
                    rateLimitFilter.filter(afterAuth, afterRate -> {
                        forwarded.set(true);
                        return Mono.empty();
                    })
            ).block();

            if (attempt <= 2) {
                assertTrue(forwarded.get(), "Login attempt " + attempt + " should be allowed");
            } else {
                assertFalse(forwarded.get(), "Login attempt 3 must be rate-limited by IP despite spoofed X-User-Id");
                assertEquals(HttpStatus.TOO_MANY_REQUESTS, loginExchange.getResponse().getStatusCode());
                assertEquals("0", loginExchange.getResponse().getHeaders()
                        .getFirst(RateLimitGlobalFilter.HEADER_RATE_LIMIT_REMAINING));
            }
        }
        assertTrue(buckets.containsKey("gateway:rate-limit:ip:10.10.0.5"));

        // 2. Authenticated user from same IP uses independent user:{userId} bucket
        String accessToken = JwtUtils.generateToken(88L, "active_user", "USER");
        for (int attempt = 1; attempt <= 3; attempt++) {
            var userExchange = MockServerWebExchange.from(MockServerHttpRequest.get("/api/documents/1")
                    .remoteAddress(new InetSocketAddress("10.10.0.5", 54321))
                    .header(HttpHeaders.AUTHORIZATION, CommonConstant.TOKEN_PREFIX + accessToken)
                    .build());
            var forwarded = new AtomicBoolean(false);
            authFilter.filter(userExchange, afterAuth ->
                    rateLimitFilter.filter(afterAuth, afterRate -> {
                        forwarded.set(true);
                        return Mono.empty();
                    })
            ).block();

            if (attempt <= 2) {
                assertTrue(forwarded.get());
            } else {
                assertFalse(forwarded.get());
                assertEquals(HttpStatus.TOO_MANY_REQUESTS, userExchange.getResponse().getStatusCode());
                assertEquals("0", userExchange.getResponse().getHeaders()
                        .getFirst(RateLimitGlobalFilter.HEADER_RATE_LIMIT_REMAINING));
            }
        }
        assertTrue(buckets.containsKey("gateway:rate-limit:user:88"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rateLimitAutomaticallyFailsOpenWhenRedisConnectionFails() {
        ReactiveStringRedisTemplate redis = mock(ReactiveStringRedisTemplate.class);
        when(redis.execute(any(RedisScript.class), anyList(), anyList()))
                .thenReturn(Flux.error(new RedisConnectionFailureException("Simulated Redis outage")));

        var rateLimitFilter = new RateLimitGlobalFilter(redis, true, "gateway:rate-limit", 10, 20);
        var exchange = MockServerWebExchange.from(MockServerHttpRequest.post("/api/users/login")
                .remoteAddress(new InetSocketAddress("127.0.0.1", 12345))
                .build());

        var forwarded = new AtomicBoolean(false);
        rateLimitFilter.filter(exchange, ex -> {
            forwarded.set(true);
            return Mono.empty();
        }).block();

        assertTrue(forwarded.get(), "Gateway must fail-open when Redis is unavailable");
        assertNotEquals(HttpStatus.TOO_MANY_REQUESTS, exchange.getResponse().getStatusCode());
    }
}

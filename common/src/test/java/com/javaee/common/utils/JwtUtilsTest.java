package com.javaee.common.utils;

import com.javaee.common.config.security.JwtAuthenticationFilter;
import com.javaee.common.constant.CommonConstant;
import com.javaee.common.exception.TokenException;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

import static org.junit.jupiter.api.Assertions.*;

class JwtUtilsTest {

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void accessTokenContainsAccessTypeAndUniqueJtiAndRejectsRefreshParsing() {
        String token1 = JwtUtils.generateToken(101L, "alice", "USER");
        String token2 = JwtUtils.generateToken(101L, "alice", "USER");

        assertTrue(JwtUtils.validateToken(token1));
        assertFalse(JwtUtils.isTokenExpired(token1));

        Claims claims1 = JwtUtils.parseAccessToken(token1);
        Claims claims2 = JwtUtils.parseAccessToken(token2);
        assertEquals(101L, claims1.get(CommonConstant.TOKEN_CLAIM_USER_ID, Long.class));
        assertEquals("alice", claims1.get(CommonConstant.TOKEN_CLAIM_USERNAME, String.class));
        assertEquals("USER", claims1.get(CommonConstant.TOKEN_CLAIM_ROLE, String.class));
        assertEquals(CommonConstant.TOKEN_TYPE_ACCESS, claims1.get(CommonConstant.TOKEN_CLAIM_TYPE, String.class));

        String jti1 = claims1.get(CommonConstant.TOKEN_CLAIM_JTI, String.class);
        String jti2 = claims2.get(CommonConstant.TOKEN_CLAIM_JTI, String.class);
        assertNotNull(jti1);
        assertFalse(jti1.isBlank());
        assertNotEquals(jti1, jti2);
        assertEquals(jti1, JwtUtils.getJti(token1));

        // Legacy compatible getters remain functional
        assertEquals(101L, JwtUtils.getUserId(token1));
        assertEquals("alice", JwtUtils.getUsername(token1));
        assertEquals("USER", JwtUtils.getRole(token1));

        // Access token cannot be parsed as refresh token
        assertThrows(TokenException.class, () -> JwtUtils.parseRefreshToken(token1));
    }

    @Test
    void refreshTokenContainsRefreshTypeAndUniqueJtiAndRejectsAccessParsing() {
        String refreshToken = JwtUtils.generateRefreshToken(202L);

        assertTrue(JwtUtils.validateToken(refreshToken));
        Claims refreshClaims = JwtUtils.parseRefreshToken(refreshToken);
        assertEquals(202L, refreshClaims.get(CommonConstant.TOKEN_CLAIM_USER_ID, Long.class));
        assertEquals(CommonConstant.TOKEN_TYPE_REFRESH, refreshClaims.get(CommonConstant.TOKEN_CLAIM_TYPE, String.class));
        assertNotNull(refreshClaims.get(CommonConstant.TOKEN_CLAIM_JTI, String.class));
        assertFalse(refreshClaims.get(CommonConstant.TOKEN_CLAIM_JTI, String.class).isBlank());

        // Refresh token cannot be parsed as access token
        assertThrows(TokenException.class, () -> JwtUtils.parseAccessToken(refreshToken));
    }

    @Test
    void jwtAuthenticationFilterRejectsRefreshTokenAndDoesNotGenerateRoleNullWhenRoleMissing() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter();

        // 1. Refresh token must NOT authenticate in downstream filter
        String refreshToken = JwtUtils.generateRefreshToken(303L);
        MockHttpServletRequest refreshReq = new MockHttpServletRequest();
        refreshReq.addHeader(CommonConstant.TOKEN_HEADER, CommonConstant.TOKEN_PREFIX + refreshToken);
        filter.doFilter(refreshReq, new MockHttpServletResponse(), new MockFilterChain());
        assertNull(SecurityContextHolder.getContext().getAuthentication());

        // 2. Access token without role must NOT produce "ROLE_null"
        String rolelessAccess = JwtUtils.generateToken(303L, "bob");
        MockHttpServletRequest accessReq = new MockHttpServletRequest();
        accessReq.addHeader(CommonConstant.TOKEN_HEADER, CommonConstant.TOKEN_PREFIX + rolelessAccess);
        filter.doFilter(accessReq, new MockHttpServletResponse(), new MockFilterChain());
        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        assertNotNull(auth);
        assertEquals(303L, auth.getPrincipal());
        assertTrue(auth.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .noneMatch(a -> a.contains("null")));
    }
}

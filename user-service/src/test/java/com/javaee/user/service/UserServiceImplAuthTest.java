package com.javaee.user.service;

import com.javaee.common.constant.CommonConstant;
import com.javaee.common.constant.ErrorCodeEnum;
import com.javaee.common.exception.BusinessException;
import com.javaee.common.model.Result;
import com.javaee.common.utils.JwtUtils;
import com.javaee.user.controller.UserController;
import com.javaee.user.dto.LoginDTO;
import com.javaee.user.entity.User;
import com.javaee.user.mapper.UserMapper;
import com.javaee.user.service.impl.UserServiceImpl;
import com.javaee.user.vo.LoginVO;
import io.jsonwebtoken.Claims;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceImplAuthTest {

    @Mock
    private UserMapper userMapper;

    @Mock
    private BCryptPasswordEncoder passwordEncoder;

    @Mock
    private StringRedisTemplate stringRedisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private UserServiceImpl userService;

    private final Map<String, String> redisStore = new ConcurrentHashMap<>();
    private final Map<String, Long> redisTtlMs = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() {
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().doAnswer(invocation -> {
            String key = invocation.getArgument(0);
            String value = invocation.getArgument(1);
            long timeout = invocation.getArgument(2);
            TimeUnit unit = invocation.getArgument(3);
            redisStore.put(key, value);
            redisTtlMs.put(key, unit.toMillis(timeout));
            return null;
        }).when(valueOperations).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));

        lenient().when(valueOperations.get(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            return redisStore.get(key);
        });

        lenient().when(stringRedisTemplate.delete(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            redisTtlMs.remove(key);
            return redisStore.remove(key) != null;
        });
    }

    @Test
    void loginPersistsRefreshJtiWithSevenDayTtlAndRefreshIssuesNewAccessToken() {
        User activeUser = buildUser(10L, "student_a", "USER", 1);
        when(userMapper.selectByUsername("student_a")).thenReturn(activeUser);
        when(userMapper.selectById(10L)).thenReturn(activeUser);
        when(passwordEncoder.matches("raw-secret", activeUser.getPassword())).thenReturn(true);

        LoginDTO loginDTO = new LoginDTO();
        loginDTO.setUsername("student_a");
        loginDTO.setPassword("raw-secret");

        LoginVO loginVO = userService.login(loginDTO);
        assertNotNull(loginVO.getAccessToken());
        assertNotNull(loginVO.getRefreshToken());

        String refreshJti = JwtUtils.getJti(loginVO.getRefreshToken());
        String refreshKey = CommonConstant.REDIS_AUTH_REFRESH_PREFIX + refreshJti;
        assertEquals("10", redisStore.get(refreshKey));
        assertEquals(TimeUnit.DAYS.toMillis(7), redisTtlMs.get(refreshKey));

        String newAccessToken = userService.refreshToken(loginVO.getRefreshToken());
        Claims newAccessClaims = JwtUtils.parseAccessToken(newAccessToken);
        assertEquals(10L, newAccessClaims.get(CommonConstant.TOKEN_CLAIM_USER_ID, Long.class));
        assertEquals("student_a", newAccessClaims.get(CommonConstant.TOKEN_CLAIM_USERNAME, String.class));
        assertEquals("USER", newAccessClaims.get(CommonConstant.TOKEN_CLAIM_ROLE, String.class));
        assertEquals(CommonConstant.TOKEN_TYPE_ACCESS, newAccessClaims.get(CommonConstant.TOKEN_CLAIM_TYPE, String.class));
    }

    @Test
    void refreshTokenRejectsAccessTokenTypeMismatch() {
        String accessToken = JwtUtils.generateToken(10L, "student_a", "USER");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.refreshToken(accessToken));
        assertEquals(ErrorCodeEnum.TOKEN_ERROR.getCode(), ex.getCode());
    }

    @Test
    void refreshTokenRejectsDisabledUserAndCleansUpRedisRefreshKey() {
        User disabledUser = buildUser(20L, "banned_user", "USER", 0);
        when(userMapper.selectById(20L)).thenReturn(disabledUser);

        String refreshToken = JwtUtils.generateRefreshToken(20L);
        String refreshKey = CommonConstant.REDIS_AUTH_REFRESH_PREFIX + JwtUtils.getJti(refreshToken);
        redisStore.put(refreshKey, "20");

        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.refreshToken(refreshToken));
        assertEquals(ErrorCodeEnum.PERMISSION_ERROR.getCode(), ex.getCode());
        assertFalse(redisStore.containsKey(refreshKey), "Disabled user's refresh credential must be removed from Redis");
    }

    @Test
    void logoutBlacklistsAccessTokenWithRemainingTtlAndRevokesRefreshToken() {
        User activeUser = buildUser(30L, "logout_user", "USER", 1);
        when(userMapper.selectByUsername("logout_user")).thenReturn(activeUser);
        when(passwordEncoder.matches("raw-secret", activeUser.getPassword())).thenReturn(true);

        LoginDTO loginDTO = new LoginDTO();
        loginDTO.setUsername("logout_user");
        loginDTO.setPassword("raw-secret");
        LoginVO loginVO = userService.login(loginDTO);

        String accessJti = JwtUtils.getJti(loginVO.getAccessToken());
        String refreshJti = JwtUtils.getJti(loginVO.getRefreshToken());
        String blacklistKey = CommonConstant.REDIS_AUTH_BLACKLIST_PREFIX + accessJti;
        String refreshKey = CommonConstant.REDIS_AUTH_REFRESH_PREFIX + refreshJti;
        assertTrue(redisStore.containsKey(refreshKey));

        userService.logout(CommonConstant.TOKEN_PREFIX + loginVO.getAccessToken(), loginVO.getRefreshToken());

        // 1. Access token JTI is blacklisted with bounded remaining TTL (0 < ttl <= 30 min)
        assertEquals("1", redisStore.get(blacklistKey));
        Long blacklistTtl = redisTtlMs.get(blacklistKey);
        assertNotNull(blacklistTtl);
        assertTrue(blacklistTtl > 0 && blacklistTtl <= TimeUnit.MINUTES.toMillis(30));

        // 2. Refresh token JTI is deleted from Redis and subsequent refresh fails
        assertFalse(redisStore.containsKey(refreshKey));
        BusinessException ex = assertThrows(BusinessException.class,
                () -> userService.refreshToken(loginVO.getRefreshToken()));
        assertEquals(ErrorCodeEnum.TOKEN_ERROR.getCode(), ex.getCode());
    }

    @Test
    void logoutDoesNotRevokeAnotherUsersRefreshToken() {
        String userAAccess = JwtUtils.generateToken(100L, "user_a", "USER");
        String userBRefresh = JwtUtils.generateRefreshToken(200L);
        String userBRefreshKey = CommonConstant.REDIS_AUTH_REFRESH_PREFIX + JwtUtils.getJti(userBRefresh);
        redisStore.put(userBRefreshKey, "200");

        userService.logout(CommonConstant.TOKEN_PREFIX + userAAccess, userBRefresh);

        assertTrue(redisStore.containsKey(CommonConstant.REDIS_AUTH_BLACKLIST_PREFIX + JwtUtils.getJti(userAAccess)));
        assertTrue(redisStore.containsKey(userBRefreshKey), "Cross-user refresh token must remain untouched");
    }

    @Test
    void userControllerLogoutForwardsAuthorizationHeaderAndOptionalRefreshToken() {
        UserController controller = new UserController();
        org.springframework.test.util.ReflectionTestUtils.setField(controller, "userService", userService);

        String accessToken = JwtUtils.generateToken(55L, "ctrl_user", "USER");
        String refreshToken = JwtUtils.generateRefreshToken(55L);
        String refreshKey = CommonConstant.REDIS_AUTH_REFRESH_PREFIX + JwtUtils.getJti(refreshToken);
        redisStore.put(refreshKey, "55");

        Result<Void> result = controller.logout(CommonConstant.TOKEN_PREFIX + accessToken, refreshToken);
        assertEquals(200, result.getCode());
        assertEquals("1", redisStore.get(CommonConstant.REDIS_AUTH_BLACKLIST_PREFIX + JwtUtils.getJti(accessToken)));
        assertFalse(redisStore.containsKey(refreshKey));
    }

    private static User buildUser(Long id, String username, String role, Integer status) {
        User user = new User();
        user.setId(id);
        user.setUsername(username);
        user.setPassword("$2a$10$syntheticHashedPasswordValue");
        user.setRole(role);
        user.setStatus(status);
        return user;
    }
}

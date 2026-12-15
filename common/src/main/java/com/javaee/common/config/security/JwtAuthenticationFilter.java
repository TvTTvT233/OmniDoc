package com.javaee.common.config.security;

import com.javaee.common.constant.CommonConstant;
import com.javaee.common.utils.JwtUtils;
import io.jsonwebtoken.Claims;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import jakarta.servlet.ServletException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * JWT认证过滤器
 * 用于验证请求中的JWT令牌并设置认证上下文
 */
@Component
public class JwtAuthenticationFilter extends OncePerRequestFilter {

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        // Stateless async redispatch has a fresh SecurityContext; validate the original
        // request's bearer again instead of treating a completed stream as anonymous.
        return false;
    }

    @Override
    protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request, jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain) 
            throws ServletException, IOException {
        try {
            // 从请求头中获取令牌
            String authHeader = request.getHeader(CommonConstant.TOKEN_HEADER);
            if (authHeader != null && authHeader.startsWith(CommonConstant.TOKEN_PREFIX)) {
                // 提取并强校验访问令牌（拒绝 refreshToken 冒充 accessToken）
                String token = authHeader.substring(CommonConstant.TOKEN_PREFIX.length()).trim();
                Claims claims = JwtUtils.parseAccessToken(token);
                Long userId = claims.get(CommonConstant.TOKEN_CLAIM_USER_ID, Long.class);
                if (userId != null) {
                    String role = claims.get(CommonConstant.TOKEN_CLAIM_ROLE, String.class);
                    List<SimpleGrantedAuthority> authorities = new ArrayList<>();
                    if (role != null && !role.isBlank()) {
                        String normalizedRole = role.trim();
                        String roleAuthority = normalizedRole.startsWith("ROLE_")
                                ? normalizedRole
                                : "ROLE_" + normalizedRole;
                        authorities.add(new SimpleGrantedAuthority(roleAuthority));
                    }
                    addGroupAuthorities(authorities, claims.get("permissionGroups"));
                    addGroupAuthorities(authorities, claims.get("groups"));

                    // 创建认证令牌
                    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
                            userId, null, authorities
                    );

                    // 设置认证详情
                    authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));

                    // 设置安全上下文
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            }
        } catch (Exception e) {
            // 令牌验证失败，清除认证上下文
            SecurityContextHolder.clearContext();
        }
        
        // 继续过滤链
        chain.doFilter(request, response);
    }

    private void addGroupAuthorities(List<SimpleGrantedAuthority> authorities, Object groupsClaim) {
        if (groupsClaim instanceof Collection<?> groups) {
            for (Object group : groups) {
                addGroupAuthority(authorities, group);
            }
            return;
        }
        if (groupsClaim instanceof String groups) {
            for (String group : groups.split("[,;]")) {
                addGroupAuthority(authorities, group);
            }
        }
    }

    private void addGroupAuthority(List<SimpleGrantedAuthority> authorities, Object rawGroup) {
        if (rawGroup == null) {
            return;
        }
        String group = rawGroup.toString().trim();
        if (group.isEmpty()) {
            return;
        }
        String authority = group.startsWith("GROUP_") ? group : "GROUP_" + group;
        authorities.add(new SimpleGrantedAuthority(authority));
    }
}

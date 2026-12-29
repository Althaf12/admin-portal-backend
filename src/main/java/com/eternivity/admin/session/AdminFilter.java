package com.eternivity.admin.session;

import com.eternivity.admin.security.JwtTokenProvider;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/** Works out, on every request, whose sign-in it carries, whether that is an admin, and whether the portal is open. */
@Component
public class AdminFilter extends OncePerRequestFilter {

    private static final String ACCESS_TOKEN_COOKIE = "access_token";

    private final JwtTokenProvider tokens;
    private final PortalSessions sessions;
    private final Set<String> adminUserIds;

    public AdminFilter(JwtTokenProvider tokens, PortalSessions sessions, @Value("${app.admin.user-ids:}") String adminUserIds) {
        this.tokens = tokens;
        this.sessions = sessions;
        this.adminUserIds = Arrays.stream(adminUserIds.split(","))
                .map(id -> id.trim().toLowerCase(Locale.ROOT))
                .filter(id -> !id.isEmpty())
                .collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String jwt = cookie(request, ACCESS_TOKEN_COOKIE);
        if (jwt != null && tokens.validateToken(jwt)) {
            String userId = tokens.getAllClaimsFromToken(jwt).getSubject();
            List<GrantedAuthority> roles = new ArrayList<>();
            if (userId != null && adminUserIds.contains(userId)) {
                roles.add(new SimpleGrantedAuthority("ROLE_ADMIN"));
                // Pages that refresh by themselves say so, and don't keep the portal open
                boolean byHand = request.getHeader("X-Background") == null;
                if (sessions.isOpen(cookie(request, sessions.cookieName()), userId, byHand)) {
                    roles.add(new SimpleGrantedAuthority("ROLE_OPEN"));
                }
            }
            SecurityContextHolder.getContext().setAuthentication(
                    new UsernamePasswordAuthenticationToken(userId, null, roles));
        }
        chain.doFilter(request, response);
    }

    static String cookie(HttpServletRequest request, String name) {
        if (request.getCookies() == null) return null;
        for (Cookie cookie : request.getCookies()) {
            if (name.equals(cookie.getName()) && !cookie.getValue().isBlank()) return cookie.getValue();
        }
        return null;
    }

    /** Only the security chain runs it, not the servlet container as well. */
    @Configuration
    static class Registration {
        @Bean
        FilterRegistrationBean<AdminFilter> adminFilterRegistration(AdminFilter filter) {
            FilterRegistrationBean<AdminFilter> registration = new FilterRegistrationBean<>(filter);
            registration.setEnabled(false);
            return registration;
        }
    }
}

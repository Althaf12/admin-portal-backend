package com.eternivity.admin.config;

import com.eternivity.admin.session.AdminFilter;
import jakarta.servlet.DispatcherType;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

/**
 * Two locks. An Eternivity sign-in of an admin account (ROLE_ADMIN) reaches only /api/session, where the
 * authenticator code is entered. Everything else also needs the session that code opens (ROLE_OPEN).
 */
@Configuration
@EnableWebSecurity
public class SecurityConfig {

    @Bean
    public SecurityFilterChain filterChain(HttpSecurity http, AdminFilter adminFilter) throws Exception {
        http
            .cors(Customizer.withDefaults())
            // Requests from other origins are refused by the CORS filter (WebConfig), and the session cookie is SameSite=Strict
            .csrf(csrf -> csrf.disable())
            .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
            .exceptionHandling(ex -> ex
                .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED))
                .accessDeniedHandler((request, response, denied) -> {
                    boolean admin = request.isUserInRole("ADMIN");
                    response.setStatus(HttpStatus.FORBIDDEN.value());
                    response.setContentType("application/json");
                    response.getWriter().write(admin
                            ? "{\"code\":\"CODE_NEEDED\",\"message\":\"Enter the code from your authenticator app\"}"
                            : "{\"code\":\"NOT_ADMIN\",\"message\":\"This account can't open the admin portal\"}");
                }))
            .authorizeHttpRequests(auth -> auth
                .dispatcherTypeMatchers(DispatcherType.ASYNC, DispatcherType.ERROR).permitAll()
                .requestMatchers(HttpMethod.OPTIONS, "/**").permitAll()
                .requestMatchers(HttpMethod.GET, "/api/health").permitAll()
                .requestMatchers("/api/session", "/api/session/*").hasRole("ADMIN")
                .anyRequest().hasRole("OPEN")
            )
            .addFilterBefore(adminFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}

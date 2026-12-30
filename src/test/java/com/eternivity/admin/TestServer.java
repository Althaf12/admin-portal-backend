package com.eternivity.admin;

import com.eternivity.admin.status.SystemCommands;
import org.springframework.boot.SpringApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.test.context.TestComponent;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Primary;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * The backend on a throwaway database, with a made-up journal and sign-in, for trying the website. The setup key is in
 * PortalTest. Run with: mvn spring-boot:test-run
 */
public class TestServer {

    @TestConfiguration
    static class Demo {

        @Bean
        @Primary
        SystemCommands demoCommands() {
            FakeCommands journal = new FakeCommands();
            long now = System.currentTimeMillis();
            String[] units = {"eternivity-auth", "expense-tracker-backend", "password-vault-backend", "cricket-scorer-backend", "task-reminder-backend"};
            for (int i = 0; i < 400; i++) {
                long at = now - (400 - i) * 420_000L;
                String unit = units[i * 7 % 5];
                if (i % 37 == 5) {
                    String id = Integer.toHexString(0x7f3a91c2 + i * 7919);
                    journal.write(at, unit, "java", java.time.Instant.ofEpochMilli(at).atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)) + " ERROR 42 --- [app] [nio-8081-exec-1] [" + id + "] c.e.e.GlobalExceptionHandler             : Unexpected error");
                    journal.write(at + 1, unit, "java", "java.lang.IllegalStateException: The statement has no table on page 2");
                    for (int n = 0; n < 14; n++) journal.write(at + 1, unit, "java", "\tat com.eternivity.example.StatementReader.read(StatementReader.java:" + (40 + n) + ")");
                } else if (i % 11 == 3) journal.app(at, unit, "WARN", "HikariPool-1 - Thread starvation or clock leap detected (housekeeper delta=1m2s)");
                else journal.app(at, unit, "INFO", i % 3 == 0 ? "Monthly balance generated for 5 accounts" : "Sent 2 reminder emails");
            }
            Thread writer = new Thread(() -> {
                for (int i = 0; ; i++) {
                    try { Thread.sleep(4000); } catch (InterruptedException ex) { return; }
                    journal.app(System.currentTimeMillis(), units[i % 5], i % 6 == 5 ? "WARN" : "INFO", "Live line " + i);
                }
            });
            writer.setDaemon(true);
            writer.start();
            return journal;
        }

        @Bean
        @org.springframework.core.annotation.Order(0)
        SecurityFilterChain demoSignIn(HttpSecurity http) throws Exception {
            return http.securityMatcher("/api/auth/**").cors(org.springframework.security.config.Customizer.withDefaults()).csrf(c -> c.disable()).authorizeHttpRequests(a -> a.anyRequest().permitAll()).build();
        }
    }

    /** Stands in for eternivity-auth. */
    @RestController
    @TestComponent
    static class DemoAuth {

        @PostMapping("/api/auth/refresh")
        ResponseEntity<Map<String, String>> refresh() {
            return ResponseEntity.ok().header("Set-Cookie", ResponseCookie.from("access_token", PortalTest.token(PortalTest.ADMIN))
                    .httpOnly(true).path("/").build().toString()).body(Map.of("message", "ok"));
        }

        @GetMapping("/api/auth/me")
        Map<String, String> me() {
            return Map.of("userId", PortalTest.ADMIN, "username", "owner");
        }
    }

    public static void main(String[] args) {
        SpringApplication app = new SpringApplication(AdminPortalApplication.class, Demo.class, DemoAuth.class);
        String url = TestDatabase.start();
        DemoData.fill(url);
        java.util.Map<String, Object> settings = new java.util.HashMap<>(Map.of(
                "spring.datasource.url", url,
                "spring.datasource.username", "root",
                "spring.datasource.password", "",
                "jwt.secret", PortalTest.SECRET,
                "app.admin.user-ids", PortalTest.ADMIN,
                "app.setup-key", PortalTest.SETUP_KEY,
                "app.token-key", "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=",
                "app.cors.allowed-origins", "http://localhost:5180",
                "app.cookie.secure", "false"));
        settings.putAll(Map.of("app.viewer.url", url.replace("/admin_test", "/eternivity_admin"), "app.viewer.username", DemoData.VIEWER, "app.viewer.password", "viewer-test"));
        app.setDefaultProperties(settings);
        app.run(args);
    }
}

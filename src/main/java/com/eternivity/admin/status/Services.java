package com.eternivity.admin.status;

import com.eternivity.admin.web.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.util.List;

/** The services on this machine that the portal shows. Only these can be asked for; a browser never names a system unit. */
@Component
public class Services {

    /** port and metricsPort are 0 for services that are not Eternivity apps; release is where the running version is linked. */
    public record Service(String id, String name, String unit, int port, String health, int metricsPort, String release) {
        public boolean app() {
            return port != 0;
        }
    }

    private final List<Service> all;

    public Services(@Value("${app.environment}") String environment) {
        all = switch (environment) {
            case "production" -> List.of(
                    app("auth", "Sign-in", "eternivity-auth", 8080, "/api/auth/me", 9180, "/opt/eternivity-auth"),
                    app("expense", "Expense Tracker", "expense-tracker-backend", 8081, "/api/health", 9181, "/opt/expense-tracker-backend"),
                    app("vault", "Password Vault", "password-vault-backend", 8082, "/api/health", 9182, "/opt/password-vault-backend"),
                    app("cricket", "Cricket Scorer", "cricket-scorer-backend", 8083, "/api/health", 9183, "/opt/cricket-scorer-backend"),
                    app("tasks", "Task Reminder", "task-reminder-backend", 8084, "/api/health", 9184, "/opt/task-reminder-backend"),
                    app("admin", "Admin portal", "admin-portal-backend", 8085, "/api/health", 9185, "/opt/admin-portal-backend"),
                    other("database", "Database", "mariadb"),
                    other("tunnel", "Cloudflare tunnel", "cloudflared-eternivity-prod"));
            case "test" -> List.of(
                    test("auth", "Sign-in", 0, "/api/auth/me"),
                    test("expense", "Expense Tracker", 1, "/api/health"),
                    test("vault", "Password Vault", 2, "/api/health"),
                    test("cricket", "Cricket Scorer", 3, "/api/health"),
                    test("tasks", "Task Reminder", 4, "/api/health"),
                    test("admin", "Admin portal", 5, "/api/health"),
                    other("database", "Database", "mariadb"),
                    other("mail", "Test mailbox", "eternivity-test-mail"));
            default -> throw new IllegalStateException("app.environment must be production or test");
        };
    }

    public List<Service> all() {
        return all;
    }

    public Service get(String id) {
        return all.stream().filter(s -> s.id().equals(id)).findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "NO_SERVICE", "There is no such app"));
    }

    private static Service app(String id, String name, String unit, int port, String health, int metricsPort, String folder) {
        return new Service(id, name, unit, port, health, metricsPort, folder + "/current");
    }

    private static Service test(String id, String name, int n, String health) {
        return app(id, name, "eternivity-test-" + id, 18080 + n, health, 9180 + n, "/opt/eternivity-test/" + id);
    }

    private static Service other(String id, String name, String unit) {
        return new Service(id, name, unit, 0, null, 0, null);
    }
}

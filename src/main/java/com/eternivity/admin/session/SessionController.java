package com.eternivity.admin.session;

import com.eternivity.admin.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

@RestController
public class SessionController {

    public record Code(String setupKey, String code) {}

    private final Authenticator authenticator;
    private final PortalSessions sessions;
    private final Activity activity;

    public SessionController(Authenticator authenticator, PortalSessions sessions, Activity activity) {
        this.authenticator = authenticator;
        this.sessions = sessions;
        this.activity = activity;
    }

    /** What the portal should show first: "setup", "code" or "open". */
    @GetMapping("/api/session")
    public Map<String, String> state(HttpServletRequest request, @AuthenticationPrincipal String userId) {
        return Map.of("state", request.isUserInRole("OPEN") ? "open" : authenticator.registered(userId) ? "code" : "setup");
    }

    @PostMapping("/api/session/setup")
    public Authenticator.Setup setup(HttpServletRequest request, @AuthenticationPrincipal String userId, @RequestBody Code body) {
        return watched(request, userId, () -> authenticator.start(userId, body.setupKey()));
    }

    @PostMapping("/api/session/register")
    public ResponseEntity<Map<String, String>> register(HttpServletRequest request, @AuthenticationPrincipal String userId, @RequestBody Code body) {
        watched(request, userId, () -> { authenticator.finish(userId, body.setupKey(), body.code()); return null; });
        activity.record(request, userId, "registered", "Authenticator set up");
        return opened(request, userId);
    }

    @PostMapping("/api/session/open")
    public ResponseEntity<Map<String, String>> open(HttpServletRequest request, @AuthenticationPrincipal String userId, @RequestBody Code body) {
        watched(request, userId, () -> { authenticator.check(userId, body.code()); return null; });
        return opened(request, userId);
    }

    @PostMapping("/api/session/close")
    public ResponseEntity<Map<String, String>> close(HttpServletRequest request, @AuthenticationPrincipal String userId) {
        ResponseCookie cookie = sessions.close(userId);
        activity.record(request, userId, "closed", null);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, cookie.toString()).body(Map.of("state", "code"));
    }

    @GetMapping("/api/activity")
    public List<Activity.Item> activity() {
        return activity.latest(200);
    }

    private ResponseEntity<Map<String, String>> opened(HttpServletRequest request, String userId) {
        activity.record(request, userId, "opened", null);
        return ResponseEntity.ok().header(HttpHeaders.SET_COOKIE, sessions.open(userId).toString()).body(Map.of("state", "open"));
    }

    private <T> T watched(HttpServletRequest request, String userId, java.util.function.Supplier<T> step) {
        try {
            return step.get();
        } catch (ApiException ex) {
            if ("WRONG_CODE".equals(ex.code())) activity.record(request, userId, "refused", ex.getMessage());
            throw ex;
        }
    }
}

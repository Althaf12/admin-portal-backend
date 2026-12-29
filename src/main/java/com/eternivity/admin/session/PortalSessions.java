package com.eternivity.admin.session;

import com.eternivity.admin.security.Secrets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/** The portal's own session, opened by an authenticator code. It ends when unused for a while, and in any case after some hours. */
@Component
public class PortalSessions {

    private final JdbcClient db;
    private final Clock clock;
    private final long idleMillis;
    private final long maxMillis;
    private final boolean secure;

    public PortalSessions(JdbcClient db, Clock clock,
                          @Value("${app.session.idle-minutes}") int idleMinutes,
                          @Value("${app.session.max-hours}") int maxHours,
                          @Value("${app.cookie.secure}") boolean secure) {
        this.db = db;
        this.clock = clock;
        this.idleMillis = Duration.ofMinutes(idleMinutes).toMillis();
        this.maxMillis = Duration.ofHours(maxHours).toMillis();
        this.secure = secure;
    }

    /** __Host- makes the browser refuse this cookie from any other address, the other apps' included. */
    public String cookieName() {
        return secure ? "__Host-admin_session" : "admin_session";
    }

    public ResponseCookie open(String userId) {
        long now = clock.millis();
        db.sql("DELETE FROM admin_session WHERE last_used_at < ? OR created_at < ?").params(now - idleMillis, now - maxMillis).update();
        String token = Secrets.randomToken();
        db.sql("INSERT INTO admin_session (token_hash, user_id, created_at, last_used_at) VALUES (?, ?, ?, ?)")
                .params(Secrets.sha256(token), userId, now, now).update();
        return cookie(token, Duration.ofMillis(maxMillis));
    }

    public boolean isOpen(String token, String userId, boolean keepOpen) {
        if (token == null) return false;
        long now = clock.millis();
        String hash = Secrets.sha256(token);
        boolean open = db.sql("SELECT COUNT(*) FROM admin_session WHERE token_hash = ? AND user_id = ? AND last_used_at >= ? AND created_at >= ?")
                .params(hash, userId, now - idleMillis, now - maxMillis).query(Integer.class).single() == 1;
        if (open && keepOpen) {
            // At most one write every half minute
            db.sql("UPDATE admin_session SET last_used_at = ? WHERE token_hash = ? AND last_used_at < ?")
                    .params(now, hash, now - 30_000).update();
        }
        return open;
    }

    /** Closes the portal on every device. */
    public ResponseCookie close(String userId) {
        db.sql("DELETE FROM admin_session WHERE user_id = ?").params(userId).update();
        return cookie("", Duration.ZERO);
    }

    private ResponseCookie cookie(String value, Duration age) {
        return ResponseCookie.from(cookieName(), value).httpOnly(true).secure(secure).sameSite("Strict").path("/").maxAge(age).build();
    }
}

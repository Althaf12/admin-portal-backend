package com.eternivity.admin.session;

import com.eternivity.admin.security.ClientAddress;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.List;

/** Who opened the portal, from where, and what they looked at. Kept for a year. */
@Component
public class Activity {

    public record Item(long at, String action, String detail, String address, String device) {}

    private static final long KEEP_MILLIS = 365L * 24 * 3600 * 1000;

    private final JdbcClient db;
    private final Clock clock;

    public Activity(JdbcClient db, Clock clock) {
        this.db = db;
        this.clock = clock;
    }

    public void record(HttpServletRequest request, String userId, String action, String detail) {
        long now = clock.millis();
        db.sql("INSERT INTO admin_activity (at, user_id, action, detail, address, device) VALUES (?, ?, ?, ?, ?, ?)")
                .params(now, userId, action, cut(detail, 300), cut(ClientAddress.of(request), 45), cut(request.getHeader("User-Agent"), 200))
                .update();
        if ("opened".equals(action)) db.sql("DELETE FROM admin_activity WHERE at < ?").params(now - KEEP_MILLIS).update();
    }

    public List<Item> latest(int count) {
        return db.sql("SELECT at, action, detail, address, device FROM admin_activity ORDER BY id DESC LIMIT ?").params(count).query(Item.class).list();
    }

    private static String cut(String text, int length) {
        return text == null || text.length() <= length ? text : text.substring(0, length);
    }
}

package com.eternivity.admin.session;

import com.eternivity.admin.security.RateLimiter;
import com.eternivity.admin.security.Secrets;
import com.eternivity.admin.security.TokenCipher;
import com.eternivity.admin.web.ApiException;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import dev.samstevens.totp.code.HashingAlgorithm;
import dev.samstevens.totp.exceptions.CodeGenerationException;
import dev.samstevens.totp.exceptions.QrGenerationException;
import dev.samstevens.totp.qr.QrData;
import dev.samstevens.totp.qr.ZxingPngQrGenerator;
import dev.samstevens.totp.secret.DefaultSecretGenerator;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The portal's own authenticator code, separate from two-step sign-in in the apps. Registering it needs the setup
 * key from the server, so that someone who only has the password can't register a phone of their own.
 */
@Component
public class Authenticator {

    private static final long STEP_MILLIS = 30_000;

    public record Setup(String secret, String qrImage) {}
    private record Pending(String secret, long since) {}

    private final JdbcClient db;
    private final TokenCipher cipher;
    private final Clock clock;
    private final String setupKey;
    private final String label;
    private final DefaultCodeGenerator codes = new DefaultCodeGenerator(HashingAlgorithm.SHA1, 6);
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** 5 wrong codes or setup keys in 15 minutes, then a pause. */
    private final RateLimiter failures;

    public Authenticator(JdbcClient db, TokenCipher cipher, Clock clock,
                         @Value("${app.setup-key:}") String setupKey, @Value("${app.environment}") String environment) {
        this.db = db;
        this.cipher = cipher;
        this.clock = clock;
        this.setupKey = setupKey.trim();
        this.label = "production".equals(environment) ? "Admin" : "Admin (test)";
        this.failures = new RateLimiter(5, 15 * 60_000L, clock);
    }

    public boolean registered(String userId) {
        return db.sql("SELECT COUNT(*) FROM admin_authenticator WHERE user_id = ?").params(userId).query(Integer.class).single() == 1;
    }

    public Setup start(String userId, String key) {
        checkSetupKey(userId, key);
        String secret = new DefaultSecretGenerator(32).generate();
        pending.put(userId, new Pending(secret, clock.millis()));
        QrData data = new QrData.Builder().label(label).secret(secret).issuer("Eternivity Admin")
                .algorithm(HashingAlgorithm.SHA1).digits(6).period(30).build();
        try {
            return new Setup(secret, "data:image/png;base64," + Base64.getEncoder().encodeToString(new ZxingPngQrGenerator().generate(data)));
        } catch (QrGenerationException ex) {
            throw new IllegalStateException(ex);
        }
    }

    public void finish(String userId, String key, String code) {
        checkSetupKey(userId, key);
        Pending waiting = pending.get(userId);
        if (waiting == null || clock.millis() - waiting.since > 15 * 60_000L) {
            throw new ApiException(HttpStatus.GONE, "SETUP_ENDED", "The setup took too long. Start it again");
        }
        long step = matchingStep(waiting.secret, code, 0);
        if (step < 0) throw wrong(userId, "That code is not right. Enter the one your app shows now");
        db.sql("INSERT INTO admin_authenticator (user_id, secret, last_step, created_at) VALUES (?, ?, ?, ?)")
                .params(userId, cipher.encrypt(waiting.secret), step, clock.millis()).update();
        pending.remove(userId);
        failures.reset(userId);
    }

    public void check(String userId, String code) {
        refuseWhenBlocked(userId);
        record Row(String secret, long lastStep) {}
        Row row = db.sql("SELECT secret, last_step FROM admin_authenticator WHERE user_id = ?").params(userId).query(Row.class)
                .optional().orElseThrow(() -> new ApiException(HttpStatus.CONFLICT, "NOT_SET_UP", "Set up the authenticator first"));
        long step = matchingStep(cipher.decrypt(row.secret), code, row.lastStep);
        // The update makes sure that of two requests with the same code only one gets in
        if (step < 0 || db.sql("UPDATE admin_authenticator SET last_step = ? WHERE user_id = ? AND last_step < ?")
                .params(step, userId, step).update() != 1) {
            throw wrong(userId, "That code is not right, or was already used. Wait for the next one");
        }
        failures.reset(userId);
    }

    /** The time step this code belongs to, one step of clock difference allowed, or -1. */
    private long matchingStep(String secret, String code, long after) {
        long now = clock.millis() / STEP_MILLIS;
        for (long step = Math.max(now - 1, after + 1); step <= now + 1; step++) {
            try {
                if (Secrets.same(codes.generate(secret, step), code)) return step;
            } catch (CodeGenerationException ex) {
                throw new IllegalStateException(ex);
            }
        }
        return -1;
    }

    private void checkSetupKey(String userId, String key) {
        refuseWhenBlocked(userId);
        if (registered(userId)) throw new ApiException(HttpStatus.CONFLICT, "ALREADY_SET_UP", "The authenticator is already set up");
        if (setupKey.length() < 20) throw new ApiException(HttpStatus.CONFLICT, "SETUP_OFF", "Setup is switched off on the server");
        if (!Secrets.same(setupKey, key == null ? null : key.trim())) throw wrong(userId, "That setup key is not right");
    }

    private void refuseWhenBlocked(String userId) {
        if (failures.isBlocked(userId)) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY", "Too many wrong tries. Wait 15 minutes");
        }
    }

    private ApiException wrong(String userId, String message) {
        failures.tryAcquire(userId);
        return new ApiException(HttpStatus.BAD_REQUEST, "WRONG_CODE", message);
    }
}

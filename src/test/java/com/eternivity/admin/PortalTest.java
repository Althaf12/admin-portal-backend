package com.eternivity.admin;

import com.eternivity.admin.status.SystemCommands;
import dev.samstevens.totp.code.DefaultCodeGenerator;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Date;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/** The two locks in front of everything: an admin's sign-in, then the portal's own code. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PortalTest {

    static final String SECRET = "test-only-secret-that-is-long-enough-for-hmac-signing!!";
    static final String ADMIN = "3f0c6f0e-6f3c-4a43-9d0b-0c1f5f6a7b8c";
    static final String SETUP_KEY = "test-setup-key-0123456789";
    static final AtomicLong AHEAD = new AtomicLong();
    static final FakeCommands COMMANDS = new FakeCommands();

    @TestConfiguration
    static class Fakes {
        @Bean
        @Primary
        SystemCommands fakeCommands() {
            return COMMANDS;
        }

        @Bean
        @Primary
        Clock movableClock() {
            return new Clock() {
                public ZoneId getZone() { return ZoneId.of("UTC"); }
                public Clock withZone(ZoneId zone) { return this; }
                public Instant instant() { return Instant.ofEpochMilli(System.currentTimeMillis() + AHEAD.get()); }
            };
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String url = TestDatabase.start();
        DemoData.fill(url);
        registry.add("app.viewer.url", () -> url.replace("/admin_test", "/eternivity_admin"));
        registry.add("app.viewer.username", () -> DemoData.VIEWER);
        registry.add("app.viewer.password", () -> "viewer-test");
        registry.add("spring.datasource.url", () -> url);
        registry.add("spring.datasource.username", () -> "root");
        registry.add("spring.datasource.password", () -> "");
        registry.add("jwt.secret", () -> SECRET);
        registry.add("app.admin.user-ids", () -> ADMIN);
        registry.add("app.setup-key", () -> SETUP_KEY);
        registry.add("app.token-key", () -> "AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=");
        registry.add("app.cors.allowed-origins", () -> "http://admin.test");
    }

    @LocalServerPort
    int port;
    @Value("${local.management.port}")
    int managementPort;
    @Autowired
    JdbcTemplate db;
    @Autowired
    Clock clock;

    final HttpClient http = HttpClient.newHttpClient();

    record Reply(int status, JsonNode body, String cookie, HttpResponse<String> raw) {}

    @BeforeEach
    void startAfresh() {
        db.execute("DELETE FROM admin_authenticator");
        db.execute("DELETE FROM admin_session");
        db.execute("DELETE FROM admin_activity");
        AHEAD.addAndGet(16 * 60_000); // past any pause for wrong codes
    }

    @Test
    void onlyAnAdminsSignInReachesTheCodeAndOnlyTheCodeOpensTheRest() throws Exception {
        for (String path : new String[]{"/api/session", "/api/overview", "/api/logs", "/api/logs/new", "/api/activity", "/api/data", "/api/data/auth/users", "/api/nothing"}) {
            assertThat(call(null, null, "GET", path, null).status()).as(path).isEqualTo(401);
            Reply stranger = call(UUID.randomUUID().toString(), null, "GET", path, null);
            assertThat(stranger.status()).as(path).isEqualTo(403);
            assertThat(stranger.body().get("code").asString()).isEqualTo("NOT_ADMIN");
        }
        assertThat(call(ADMIN, null, "GET", "/api/session", null).body().get("state").asString()).isEqualTo("setup");
        assertThat(call(ADMIN, null, "GET", "/api/overview", null).body().get("code").asString()).isEqualTo("CODE_NEEDED");
        assertThat(call(ADMIN, "made-up", "GET", "/api/logs", null).status()).isEqualTo(403);

        String secret = register();
        assertThat(call(ADMIN, null, "GET", "/api/session", null).body().get("state").asString()).isEqualTo("code");
        String open = open(secret);
        assertThat(call(ADMIN, open, "GET", "/api/session", null).body().get("state").asString()).isEqualTo("open");
        assertThat(call(ADMIN, open, "GET", "/api/overview", null).status()).isEqualTo(200);
        assertThat(call(UUID.randomUUID().toString(), open, "GET", "/api/overview", null).status()).as("someone else with this cookie").isEqualTo(403);
        assertThat(call(null, open, "GET", "/api/overview", null).status()).as("the cookie alone").isEqualTo(401);
    }

    @Test
    void registeringNeedsTheSetupKeyAndHappensOnce() throws Exception {
        assertThat(post("/api/session/setup", "{\"setupKey\":\"guess\"}").status()).isEqualTo(400);
        assertThat(post("/api/session/register", "{\"setupKey\":\"guess\",\"code\":\"123456\"}").status()).isEqualTo(400);
        register();
        assertThat(post("/api/session/setup", "{\"setupKey\":\"" + SETUP_KEY + "\"}").status()).as("a second phone").isEqualTo(409);
        assertThat(db.queryForObject("SELECT secret FROM admin_authenticator", String.class)).hasSizeGreaterThan(60);
    }

    @Test
    void aCodeWorksOnceAndGuessingIsStopped() throws Exception {
        String secret = register();
        AHEAD.addAndGet(60_000);
        String code = code(secret);
        assertThat(post("/api/session/open", "{\"code\":\"" + code + "\"}").status()).isEqualTo(200);
        assertThat(post("/api/session/open", "{\"code\":\"" + code + "\"}").status()).as("used again").isEqualTo(400);
        for (int i = 0; i < 4; i++) assertThat(post("/api/session/open", "{\"code\":\"abcdef\"}").status()).isEqualTo(400);
        AHEAD.addAndGet(60_000);
        assertThat(post("/api/session/open", "{\"code\":\"" + code(secret) + "\"}").status()).as("even the right one").isEqualTo(429);
    }

    @Test
    void theSessionEndsWhenUnusedAndPagesThatRefreshThemselvesDoNotKeepItOpen() throws Exception {
        String open = open(register());
        AHEAD.addAndGet(20 * 60_000);
        assertThat(call(ADMIN, open, "GET", "/api/overview", null).status()).as("used").isEqualTo(200);
        AHEAD.addAndGet(20 * 60_000);
        assertThat(background(open).statusCode()).as("still open").isEqualTo(200);
        AHEAD.addAndGet(20 * 60_000);
        assertThat(background(open).statusCode()).as("nobody used it for 40 minutes").isEqualTo(403);
    }

    @Test
    void theSessionEndsAfterEightHoursAndWhenClosed() throws Exception {
        String secret = register();
        String open = open(secret);
        for (int i = 0; i < 23; i++) {
            AHEAD.addAndGet(20 * 60_000);
            assertThat(call(ADMIN, open, "GET", "/api/overview", null).status()).isEqualTo(200);
        }
        AHEAD.addAndGet(21 * 60_000);
        assertThat(call(ADMIN, open, "GET", "/api/overview", null).status()).isEqualTo(403);

        String again = open(secret);
        assertThat(call(ADMIN, again, "POST", "/api/session/close", null).status()).isEqualTo(200);
        assertThat(call(ADMIN, again, "GET", "/api/overview", null).status()).isEqualTo(403);
    }

    @Test
    void theCookieIsLockedToThisAddressAndOtherSitesAreRefused() throws Exception {
        String secret = register();
        AHEAD.addAndGet(60_000);
        Reply opened = post("/api/session/open", "{\"code\":\"" + code(secret) + "\"}");
        assertThat(opened.raw().headers().firstValue("Set-Cookie").orElseThrow())
                .startsWith("__Host-admin_session=").contains("HttpOnly", "Secure", "SameSite=Strict", "Path=/").doesNotContain("Domain");
        HttpRequest preflight = request(null, null, "/api/overview").header("Origin", "http://admin.test")
                .header("Access-Control-Request-Method", "GET").header("Access-Control-Request-Headers", "x-background")
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody()).build();
        assertThat(http.send(preflight, HttpResponse.BodyHandlers.ofString()).headers().firstValue("Access-Control-Allow-Origin")).contains("http://admin.test");
        HttpRequest foreign = request(ADMIN, opened.cookie(), "/api/session/close").header("Origin", "https://tasks.eternivity.com")
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        assertThat(http.send(foreign, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }

    @Test
    void showsLogsAndRemembersWhoLooked() throws Exception {
        String open = open(register());
        COMMANDS.app(clock.millis(), "expense-tracker-backend", "ERROR", "Import failed");
        JsonNode logs = call(ADMIN, open, "GET", "/api/logs?service=expense&level=ERROR&search=import", null).body();
        assertThat(logs.get("entries").get(0).get("message").asString()).isEqualTo("Import failed");
        assertThat(call(ADMIN, open, "GET", "/api/logs?service=ssh", null).status()).as("not one of ours").isEqualTo(404);
        assertThat(call(ADMIN, open, "GET", "/api/logs/new?service=all", null).body().get("next").asString()).startsWith("s=");
        String activity = call(ADMIN, open, "GET", "/api/activity", null).raw().body();
        assertThat(activity).contains("\"opened\"", "\"registered\"", "expense, search: import");
    }

    @Test
    void showsTablesAndRemembersWhoLooked() throws Exception {
        String open = open(register());
        assertThat(call(ADMIN, open, "GET", "/api/data", null).body()).hasSize(6);
        JsonNode rows = call(ADMIN, open, "GET", "/api/data/expense/expenses?search=petrol&where=user_id~is~" + ADMIN + "&where=expense_amount~to~500&size=5", null).body();
        assertThat(rows.get("rows")).hasSize(5);
        assertThat(rows.get("rows").get(0).get(2).asString()).isEqualTo("Petrol");
        assertThat(call(ADMIN, open, "GET", "/api/data/expense/expenses?where=user_id", null).status()).isEqualTo(400);
        assertThat(call(ADMIN, open, "GET", "/api/data/mysql/user", null).status()).isEqualTo(404);
        assertThat(call(ADMIN, open, "POST", "/api/data/expense/expenses", "{}").status()).as("only reading").isEqualTo(405);
        assertThat(call(ADMIN, open, "GET", "/api/activity", null).raw().body()).contains("\"data\"", "expense, expenses, search: petrol, user_id is " + ADMIN);
    }

    @Test
    void theOverviewSaysWhatIsDown() throws Exception {
        COMMANDS.app(clock.millis() - 90 * 60_000, "task-reminder-backend", "ERROR", "Mail refused");
        JsonNode overview = call(ADMIN, open(register()), "GET", "/api/overview", null).body();
        assertThat(overview.get("apps")).hasSize(8);
        assertThat(overview.get("apps").get(4).get("errorsByHour")).hasSize(24);
        assertThat(overview.get("apps").get(4).get("errorsByHour").get(22).asInt()).as("an hour and a half ago").isEqualTo(1);
        assertThat(overview.get("apps").get(3).get("name").asString()).isEqualTo("Cricket Scorer");
        assertThat(overview.get("apps").get(3).get("state").asString()).isEqualTo("down");
        assertThat(overview.get("apps").get(6).get("state").asString()).isEqualTo("up");
        assertThat(overview.get("backup").get("result").asString()).isEqualTo("ok");
        assertThat(overview.get("backup").get("lastAt").asLong()).isPositive();
        assertThat(overview.get("machine").get("diskBytes").asLong()).isPositive();
    }

    @Test
    void metricsAreOnlyOnTheirOwnPort() throws Exception {
        assertThat(call(null, null, "GET", "/actuator/prometheus", null).status()).isEqualTo(401);
        assertThat(call(ADMIN, null, "GET", "/actuator/prometheus", null).status()).isEqualTo(403);
        HttpRequest own = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + managementPort + "/actuator/prometheus")).build();
        assertThat(http.send(own, HttpResponse.BodyHandlers.ofString()).body()).contains("jvm_memory");
    }

    private String register() throws Exception {
        String secret = post("/api/session/setup", "{\"setupKey\":\"" + SETUP_KEY + "\"}").body().get("secret").asString();
        assertThat(post("/api/session/register", "{\"setupKey\":\"" + SETUP_KEY + "\",\"code\":\"" + code(secret) + "\"}").status()).isEqualTo(200);
        return secret;
    }

    private String open(String secret) throws Exception {
        AHEAD.addAndGet(60_000);
        Reply opened = post("/api/session/open", "{\"code\":\"" + code(secret) + "\"}");
        assertThat(opened.status()).isEqualTo(200);
        return opened.cookie();
    }

    private String code(String secret) throws Exception {
        return new DefaultCodeGenerator().generate(secret, clock.millis() / 30_000);
    }

    private Reply post(String path, String body) throws Exception {
        return call(ADMIN, null, "POST", path, body);
    }

    private HttpResponse<String> background(String session) throws Exception {
        return http.send(request(ADMIN, session, "/api/overview").header("X-Background", "1").build(), HttpResponse.BodyHandlers.ofString());
    }

    private Reply call(String userId, String session, String method, String path, String body) throws Exception {
        HttpRequest request = request(userId, session, path).header("Content-Type", "application/json")
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build();
        HttpResponse<String> r = http.send(request, HttpResponse.BodyHandlers.ofString());
        boolean json = r.headers().firstValue("Content-Type").orElse("").contains("json") && !r.body().isEmpty();
        String cookie = r.headers().firstValue("Set-Cookie").map(c -> c.split(";")[0].substring(c.indexOf('=') + 1)).orElse(null);
        return new Reply(r.statusCode(), json ? JsonMapper.builder().build().readTree(r.body()) : null, cookie, r);
    }

    private HttpRequest.Builder request(String userId, String session, String path) {
        StringBuilder cookies = new StringBuilder();
        if (userId != null) cookies.append("access_token=").append(token(userId));
        if (session != null) cookies.append(cookies.isEmpty() ? "" : "; ").append("__Host-admin_session=").append(session);
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        return cookies.isEmpty() ? b : b.header("Cookie", cookies.toString());
    }

    static String token(String userId) {
        return Jwts.builder().subject(userId).claim("type", "access").claim("username", "owner")
                .expiration(new Date(System.currentTimeMillis() + 600_000))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
    }
}

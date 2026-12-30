package com.eternivity.admin.status;

import com.eternivity.admin.logs.LogReader;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** How the services and the machine are doing right now. Figures that can't be read are null, never invented. */
@Component
public class StatusService {

    /** errorsByHour: the last 24 hours, the oldest first. state: up, starting, failing (runs but answers with an error or not at all) or down. */
    public record App(String id, String name, boolean app, String state, Long startedAt, Long restarts, Long memoryBytes,
                      Integer answerMillis, String version, Long installedAt, int[] errorsByHour, Requests requests) {}

    /** Counted since the app last started. */
    public record Requests(long total, long failed) {}

    public record Machine(int processors, Double load, Long memoryBytes, Long memoryFreeBytes, long diskBytes, long diskFreeBytes, Long upSeconds) {}

    /** result: ok, failed, or none when this server makes no backups. */
    public record Backup(String result, Long lastAt) {}

    public record Overview(long at, String environment, List<App> apps, Machine machine, Backup backup) {}

    private record Cached(long at, int[] errors) {}

    private static final Pattern REQUEST_COUNT = Pattern.compile("^http_server_requests_seconds_count\\{(.*)} ([0-9.E+]+)$");
    private static final Pattern STATUS = Pattern.compile("status=\"(\\d+)\"");
    private static final Duration LIMIT = Duration.ofSeconds(4);

    private final Services services;
    private final SystemCommands commands;
    private final LogReader logs;
    private final Clock clock;
    private final String environment;
    private final Path proc;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    private final Map<String, Cached> errors = new ConcurrentHashMap<>();

    public StatusService(Services services, SystemCommands commands, LogReader logs, Clock clock,
                         @Value("${app.environment}") String environment, @Value("${app.proc:/proc}") String proc) {
        this.services = services;
        this.commands = commands;
        this.logs = logs;
        this.clock = clock;
        this.environment = environment;
        this.proc = Path.of(proc);
    }

    public Overview overview() {
        Map<String, Map<String, String>> units = units();
        List<CompletableFuture<App>> apps = services.all().stream()
                .map(service -> CompletableFuture.supplyAsync(() -> app(service, units.getOrDefault(service.unit() + ".service", Map.of()))))
                .toList();
        return new Overview(clock.millis(), environment, apps.stream().map(CompletableFuture::join).toList(), machine(), backup());
    }

    private App app(Services.Service service, Map<String, String> unit) {
        String active = unit.getOrDefault("ActiveState", "unknown");
        Long started = seconds(unit.get("ActiveEnterTimestamp"));
        Integer answer = null;
        Requests requests = null;
        String state = switch (active) {
            case "active" -> "up";
            case "activating", "reloading" -> "starting";
            default -> "down";
        };
        if (service.app() && "up".equals(state)) {
            answer = answerMillis("http://127.0.0.1:" + service.port() + service.health());
            if (answer == null) state = started != null && clock.millis() - started < 90_000 ? "starting" : "failing";
            requests = requests("http://127.0.0.1:" + service.metricsPort() + "/actuator/prometheus");
        }
        String version = null;
        Long installed = null;
        if (service.release() != null) {
            try {
                Path link = Path.of(service.release());
                version = Files.readSymbolicLink(link).getFileName().toString();
                installed = Files.getLastModifiedTime(link, LinkOption.NOFOLLOW_LINKS).toMillis();
            } catch (IOException | RuntimeException ex) {
                // Not installed here
            }
        }
        return new App(service.id(), service.name(), service.app(), state, started, number(unit.get("NRestarts")), number(unit.get("MemoryCurrent")),
                answer, version, installed, service.app() ? errorsByHour(service) : null, requests);
    }

    private int[] errorsByHour(Services.Service service) {
        long now = clock.millis();
        Cached cached = errors.get(service.id());
        if (cached == null || now - cached.at > 60_000) {
            cached = new Cached(now, logs.errorsByHour(service, now));
            errors.put(service.id(), cached);
        }
        return cached.errors;
    }

    /** One call for all units; blocks of Name=value lines, with an empty line between units. */
    private Map<String, Map<String, String>> units() {
        List<String> command = new ArrayList<>(List.of("systemctl", "show", "--timestamp=unix",
                "--property=Id,ActiveState,ActiveEnterTimestamp,NRestarts,MemoryCurrent"));
        services.all().forEach(service -> command.add(service.unit() + ".service"));
        Map<String, Map<String, String>> units = new HashMap<>();
        for (Map<String, String> unit : show(command)) units.put(unit.getOrDefault("Id", ""), unit);
        return units;
    }

    private Backup backup() {
        List<Map<String, String>> shown = show(List.of("systemctl", "show", "--timestamp=unix",
                "--property=LoadState,LastTriggerUSec,Result", "eternivity-backup.timer", "eternivity-backup.service"));
        if (shown.size() != 2 || !"loaded".equals(shown.get(0).get("LoadState"))) return new Backup("none", null);
        return new Backup("success".equals(shown.get(1).get("Result")) ? "ok" : "failed", localTime(shown.get(0).get("LastTriggerUSec")));
    }

    private List<Map<String, String>> show(List<String> command) {
        List<Map<String, String>> blocks = new ArrayList<>();
        blocks.add(new HashMap<>());
        commands.run(command, LIMIT, line -> {
            int equals = line.indexOf('=');
            if (line.isEmpty()) blocks.add(new HashMap<>());
            else if (equals > 0) blocks.get(blocks.size() - 1).put(line.substring(0, equals), line.substring(equals + 1));
            return true;
        });
        blocks.removeIf(Map::isEmpty);
        return blocks;
    }

    /** How long the app took to answer; null when it did not, or with a server error. Not signed in (401) counts as fine. */
    private Integer answerMillis(String url) {
        long start = System.nanoTime();
        String body = get(url, true);
        return body == null ? null : (int) ((System.nanoTime() - start) / 1_000_000);
    }

    private Requests requests(String url) {
        String metrics = get(url, false);
        if (metrics == null) return null;
        double total = 0, failed = 0;
        for (String line : metrics.split("\n")) {
            Matcher m = REQUEST_COUNT.matcher(line);
            if (!m.matches()) continue;
            double count = Double.parseDouble(m.group(2));
            Matcher status = STATUS.matcher(m.group(1));
            total += count;
            if (status.find() && status.group(1).startsWith("5")) failed += count;
        }
        return new Requests((long) total, (long) failed);
    }

    private String get(String url, boolean anyAnswer) {
        try {
            HttpResponse<String> answer = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(LIMIT).build(), HttpResponse.BodyHandlers.ofString());
            return (anyAnswer ? answer.statusCode() < 500 : answer.statusCode() == 200) ? answer.body() : null;
        } catch (IOException ex) {
            return null;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    private Machine machine() {
        Map<String, Long> memory = new HashMap<>();
        for (String line : read("meminfo").split("\n")) {
            String[] parts = line.split("\\s+");
            if (parts.length >= 2 && parts[1].matches("\\d+")) memory.put(parts[0], Long.parseLong(parts[1]) * 1024);
        }
        String load = read("loadavg").split(" ")[0];
        String up = read("uptime").split("[ .]")[0];
        File disk = new File("/");
        return new Machine(Runtime.getRuntime().availableProcessors(), load.isBlank() ? null : Double.valueOf(load),
                memory.get("MemTotal:"), memory.get("MemAvailable:"), disk.getTotalSpace(), disk.getUsableSpace(), number(up));
    }

    private String read(String file) {
        try {
            return Files.readString(proc.resolve(file));
        } catch (IOException ex) {
            return "";
        }
    }

    private static Long number(String value) {
        return value != null && value.matches("\\d{1,18}") ? Long.valueOf(value) : null;
    }

    /** "Tue 2026-12-29 02:30:01 IST", which systemctl writes here whatever --timestamp says. The zone is this machine's. */
    private static Long localTime(String value) {
        Matcher m = Pattern.compile("(\\d{4}-\\d\\d-\\d\\d) (\\d\\d:\\d\\d:\\d\\d)").matcher(value == null ? "" : value);
        return m.find() ? LocalDateTime.parse(m.group(1) + "T" + m.group(2)).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli() : null;
    }

    /** systemctl's "@1798557812" as milliseconds. */
    private static Long seconds(String value) {
        Long seconds = value == null || !value.startsWith("@") ? null : number(value.substring(1));
        return seconds == null || seconds == 0 ? null : seconds * 1000;
    }
}

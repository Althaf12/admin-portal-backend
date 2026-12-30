package com.eternivity.admin.logs;

import com.eternivity.admin.status.Services;
import com.eternivity.admin.status.SystemCommands;
import com.eternivity.admin.web.ApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The services' logs, read from the system journal, which already keeps them. The app needs membership of the group
 * systemd-journal and nothing else. The lines of a stack trace are put back together with the line they belong to.
 */
@Component
public class LogReader {

    /** request: the ID that all lines of one request share, if any. detail holds the lines that follow the first, such as a stack trace. continued: belongs to an entry sent earlier. */
    public record Entry(String cursor, long at, String service, String level, String source, String request,
                        String message, String detail, boolean continued) {}

    /**
     * entries: newest first from {@link #older}, oldest first from {@link #newer}.
     * next: where to go on, or null when there is nothing further. complete: false when the time ran out before enough was found.
     */
    public record Page(List<Entry> entries, String next, boolean complete) {}

    public record Filter(List<Services.Service> services, String level, String search, Long from, Long to) {}

    private record Line(String cursor, long at, String service, String identifier, int priority, String text) {}

    // 2026-12-29T20:53:44.665+05:30  INFO 2935572 --- [eternivity-auth] [           main] c.e.a.Application : Started
    private static final Pattern APP_LINE = Pattern.compile(
            "^\\d{4}-\\d\\d-\\d\\dT\\S+\\s+(TRACE|DEBUG|INFO|WARN|ERROR|FATAL)\\s+\\d+ --- (?:\\[[^\\]]*\\] ?)*?(?:\\[([0-9a-f]{8})\\] )?([^\\[\\s]\\S*)\\s+: (.*)$", Pattern.DOTALL);
    private static final Pattern CURSOR = Pattern.compile("[a-z0-9=;]{20,300}");
    private static final List<String> LEVELS = List.of("INFO", "WARN", "ERROR");
    private static final int MAX_LINES = 200_000;
    private static final int MAX_NEW_LINES = 2_000;
    private static final int MAX_DETAIL_LINES = 400;
    private static final Duration LIMIT = Duration.ofSeconds(8);

    private final SystemCommands commands;
    private final ObjectMapper json;

    public LogReader(SystemCommands commands, ObjectMapper json) {
        this.commands = commands;
        this.json = json;
    }

    /** Backwards in time from {@code cursor}, or from the filter's end, or from now. */
    public Page older(Filter filter, String cursor, int count) {
        List<String> command = command(filter);
        command.add("--reverse");
        // journalctl takes either a cursor or a start time, so with a cursor the start is checked below
        if (cursor != null) command.add("--after-cursor=" + checked(cursor));
        else {
            if (filter.from != null) command.add("--since=@" + filter.from / 1000);
            if (filter.to != null) command.add("--until=@" + (filter.to / 1000 + 1));
        }
        List<Entry> found = new ArrayList<>();
        Map<String, LinkedList<String>> waiting = new HashMap<>();
        String[] last = {cursor};
        int[] seen = {0};
        boolean[] pastStart = {false};
        SystemCommands.End end = commands.run(command, LIMIT, raw -> {
            Line line = parse(raw, filter.services);
            if (line == null) return true;
            if (filter.to != null && line.at > filter.to) return true; // journalctl counts in whole seconds
            if (filter.from != null && line.at < filter.from) {
                pastStart[0] = true;
                return false;
            }
            last[0] = line.cursor;
            LinkedList<String> after = waiting.computeIfAbsent(line.service, s -> new LinkedList<>());
            Entry entry = entry(line);
            if (entry == null) {
                after.addFirst(line.text);
                if (after.size() > MAX_DETAIL_LINES) after.removeLast();
            } else {
                entry = with(entry, after);
                after.clear();
                if (matches(entry, filter)) found.add(entry);
            }
            // Stop only between entries, so that no stack trace is cut in two
            boolean between = waiting.values().stream().allMatch(List::isEmpty);
            return ++seen[0] < MAX_LINES && (found.size() < count || !between);
        });
        boolean nothingLeft = end == SystemCommands.End.FINISHED || pastStart[0];
        return new Page(found, nothingLeft ? null : last[0], nothingLeft || found.size() >= count);
    }

    /** What was written after {@code cursor}; without one, only the place to go on from. */
    public Page newer(Filter filter, String cursor) {
        if (cursor == null) {
            List<String> command = command(filter);
            command.addAll(List.of("--reverse", "--lines=1"));
            String[] newest = {null};
            commands.run(command, LIMIT, raw -> {
                Line line = parse(raw, filter.services);
                if (line != null) newest[0] = line.cursor;
                return line == null;
            });
            return new Page(List.of(), newest[0], true);
        }
        List<String> command = command(filter);
        command.add("--after-cursor=" + checked(cursor));
        List<Entry> found = new ArrayList<>();
        Map<String, Entry> open = new HashMap<>();
        Map<String, LinkedList<String>> details = new HashMap<>();
        String[] last = {cursor};
        int[] seen = {0};
        SystemCommands.End end = commands.run(command, LIMIT, raw -> {
            Line line = parse(raw, filter.services);
            if (line == null) return true;
            last[0] = line.cursor;
            Entry entry = entry(line);
            if (entry != null) {
                finish(line.service, open, details, filter, found);
                open.put(line.service, entry);
            } else {
                // The first line of this entry was sent the last time
                open.computeIfAbsent(line.service, s -> new Entry(line.cursor, line.at, s, "INFO", "", null, "", null, true));
                LinkedList<String> lines = details.computeIfAbsent(line.service, s -> new LinkedList<>());
                if (lines.size() < MAX_DETAIL_LINES) lines.add(line.text);
            }
            return ++seen[0] < MAX_NEW_LINES;
        });
        for (String service : List.copyOf(open.keySet())) finish(service, open, details, filter, found);
        found.sort(java.util.Comparator.comparingLong(Entry::at));
        return new Page(found, last[0], end == SystemCommands.End.FINISHED);
    }

    /** How many errors a service logged in each of the 24 hours before now, the oldest first. */
    public int[] errorsByHour(Services.Service service, long now) {
        int[] errors = new int[24];
        int[] seen = {0};
        long since = now - 24 * 3600_000L;
        commands.run(List.of("journalctl", "--quiet", "--no-pager", "--output=cat", "--unit=" + service.unit(),
                "--since=@" + since / 1000, "--grep=^\\S+ +(ERROR|FATAL) \\d+ ---"), LIMIT, line -> {
            // Every line of an app begins with its time: 2026-12-29T20:53:44.665+05:30
            try {
                long at = OffsetDateTime.parse(line.substring(0, line.indexOf(' '))).toInstant().toEpochMilli();
                if (at >= since) errors[(int) Math.min(23, (at - since) / 3600_000L)]++;
            } catch (DateTimeParseException ex) {
                // Not a line of an app after all
            }
            return ++seen[0] < 10_000;
        });
        return errors;
    }

    private static void finish(String service, Map<String, Entry> open, Map<String, LinkedList<String>> details, Filter filter, List<Entry> found) {
        Entry entry = open.remove(service);
        LinkedList<String> lines = details.remove(service);
        if (entry == null) return;
        entry = with(entry, lines == null ? List.of() : lines);
        if (entry.continued || matches(entry, filter)) found.add(entry);
    }

    private static List<String> command(Filter filter) {
        List<String> command = new ArrayList<>(List.of("journalctl", "--quiet", "--no-pager", "--output=json",
                "--output-fields=MESSAGE,PRIORITY,SYSLOG_IDENTIFIER,_SYSTEMD_UNIT,UNIT"));
        for (Services.Service service : filter.services) command.add("--unit=" + service.unit());
        return command;
    }

    private static String checked(String cursor) {
        if (!CURSOR.matcher(cursor).matches()) throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_CURSOR", "Load the logs again");
        return cursor;
    }

    private Line parse(String raw, List<Services.Service> services) {
        JsonNode node;
        try {
            node = json.readTree(raw);
        } catch (RuntimeException ex) {
            return null;
        }
        // systemd's own lines about a service ("Started ...") name it in UNIT
        String unit = node.path("UNIT").asString(node.path("_SYSTEMD_UNIT").asString(""));
        String service = services.stream().filter(s -> unit.equals(s.unit() + ".service")).map(Services.Service::id)
                .findFirst().orElse(services.size() == 1 ? services.get(0).id() : null);
        String cursor = node.path("__CURSOR").asString(null);
        if (service == null || cursor == null) return null;
        return new Line(cursor, Long.parseLong(node.path("__REALTIME_TIMESTAMP").asString("0")) / 1000, service,
                node.path("SYSLOG_IDENTIFIER").asString(""), Integer.parseInt(node.path("PRIORITY").asString("6")), text(node.path("MESSAGE")));
    }

    /** journalctl writes a message with unusual characters as a list of bytes, and a very long one as null. */
    private static String text(JsonNode message) {
        if (message.isArray()) {
            byte[] bytes = new byte[message.size()];
            for (int i = 0; i < bytes.length; i++) bytes[i] = (byte) message.get(i).asInt();
            return new String(bytes, StandardCharsets.UTF_8);
        }
        return message.isNull() ? "(a message too long to show)" : message.asString("");
    }

    /** The entry this line begins, or null when it goes on with the one before. */
    private static Entry entry(Line line) {
        if ("java".equals(line.identifier)) {
            Matcher m = APP_LINE.matcher(line.text);
            if (!m.matches()) return null;
            String level = switch (m.group(1)) {
                case "ERROR", "FATAL" -> "ERROR";
                case "WARN" -> "WARN";
                default -> "INFO";
            };
            return new Entry(line.cursor, line.at, line.service, level, m.group(3), m.group(2), m.group(4), null, false);
        }
        String text = line.text.toLowerCase(Locale.ROOT);
        String level = line.priority <= 3 || text.contains("[error]") || text.contains(" err ") ? "ERROR"
                : line.priority == 4 || text.contains("[warning]") || text.contains(" wrn ") ? "WARN" : "INFO";
        return new Entry(line.cursor, line.at, line.service, level, line.identifier, null, line.text, null, false);
    }

    private static Entry with(Entry e, List<String> lines) {
        String detail = lines.stream().collect(Collectors.joining("\n")).stripTrailing();
        return new Entry(e.cursor, e.at, e.service, e.level, e.source, e.request, e.message, detail.isBlank() ? null : detail, e.continued);
    }

    private static boolean matches(Entry entry, Filter filter) {
        if (filter.level != null && LEVELS.indexOf(entry.level) < LEVELS.indexOf(filter.level)) return false;
        if (filter.search == null) return true;
        String search = filter.search.toLowerCase(Locale.ROOT);
        return (entry.source + " " + (entry.request == null ? "" : entry.request) + " " + entry.message + "\n" + (entry.detail == null ? "" : entry.detail)).toLowerCase(Locale.ROOT).contains(search);
    }
}

package com.eternivity.admin;

import com.eternivity.admin.status.SystemCommands;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

/** journalctl and systemctl on a machine that has neither: a small made-up journal, read the way journalctl would. */
public class FakeCommands extends SystemCommands {

    private record Line(int n, long at, String unit, String identifier, String text) {}

    public final List<List<String>> asked = new ArrayList<>();
    private final List<Line> journal = new ArrayList<>();

    public synchronized void write(long at, String unit, String identifier, String text) {
        journal.add(new Line(journal.size(), at, unit, identifier, text));
    }

    /** A line as the apps write it. */
    public void app(long at, String unit, String level, String message) {
        write(at, unit, "java", java.time.Instant.ofEpochMilli(at).atOffset(java.time.ZoneOffset.ofHoursMinutes(5, 30)).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME) + " " + (level.length() == 4 ? " " : "") + level
                + " 4242 --- [app] [           main] c.e.Example                              : " + message);
    }

    public static String cursor(int n) {
        return "s=0123456789abcdef0123456789abcdef;i=" + n;
    }

    @Override
    public synchronized End run(List<String> command, Duration limit, Predicate<String> line) {
        asked.add(command);
        if (command.get(0).equals("systemctl")) return systemctl(command, line);
        List<String> units = values(command, "--unit=");
        List<Line> lines = new ArrayList<>(journal.stream().filter(l -> units.contains(l.unit)).toList());
        boolean reverse = command.contains("--reverse");
        for (String since : values(command, "--since=@")) lines.removeIf(l -> l.at / 1000 < Long.parseLong(since));
        for (String until : values(command, "--until=@")) lines.removeIf(l -> l.at / 1000 > Long.parseLong(until));
        for (String after : values(command, "--after-cursor=")) {
            int n = Integer.parseInt(after.substring(after.lastIndexOf('=') + 1));
            lines.removeIf(l -> reverse ? l.n >= n : l.n <= n);
        }
        if (!values(command, "--grep=").isEmpty()) lines.removeIf(l -> !l.text.contains(" ERROR "));
        if (reverse) java.util.Collections.reverse(lines);
        for (Line l : lines) {
            String json = "{\"__CURSOR\":\"" + cursor(l.n) + "\",\"__REALTIME_TIMESTAMP\":\"" + l.at * 1000 + "\",\"PRIORITY\":\"6\",\"SYSLOG_IDENTIFIER\":\""
                    + l.identifier + "\",\"" + ("systemd".equals(l.identifier) ? "UNIT" : "_SYSTEMD_UNIT") + "\":\"" + l.unit + ".service\",\"MESSAGE\":"
                    + (l.text.startsWith("bytes:") ? Arrays.toString(l.text.substring(6).getBytes(java.nio.charset.StandardCharsets.UTF_8)) : quote(l.text)) + "}";
            if (!line.test(command.contains("--output=cat") ? l.text : json)) return End.STOPPED;
        }
        return End.FINISHED;
    }

    private static End systemctl(List<String> command, Predicate<String> line) {
        if (command.contains("eternivity-backup.timer")) {
            for (String l : "LastTriggerUSec=Tue 2026-12-29 02:30:01 IST\nResult=success\nLoadState=loaded\n\nResult=success\nLoadState=loaded".split("\n")) line.test(l);
            return End.FINISHED;
        }
        long started = System.currentTimeMillis() / 1000 - 90_000;
        for (String unit : command.stream().filter(c -> c.endsWith(".service")).toList()) {
            boolean down = unit.startsWith("cricket");
            for (String l : ("NRestarts=" + (down ? 3 : 0) + "\nMemoryCurrent=" + (down ? "[not set]" : "213270528") + "\nId=" + unit
                    + "\nActiveState=" + (down ? "failed" : "active") + "\nActiveEnterTimestamp=" + (down ? "" : "@" + started) + "\n").split("\n", -1)) line.test(l);
        }
        return End.FINISHED;
    }

    private static List<String> values(List<String> command, String option) {
        return command.stream().filter(c -> c.startsWith(option)).map(c -> c.substring(option.length())).toList();
    }

    private static String quote(String text) {
        return "\"" + text.replace("\\", "\\\\").replace("\"", "\\\"").replace("\t", "\\t") + "\"";
    }
}

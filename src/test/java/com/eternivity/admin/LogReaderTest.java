package com.eternivity.admin;

import com.eternivity.admin.logs.LogReader;
import com.eternivity.admin.logs.LogReader.Entry;
import com.eternivity.admin.logs.LogReader.Filter;
import com.eternivity.admin.logs.LogReader.Page;
import com.eternivity.admin.status.Services;
import com.eternivity.admin.web.ApiException;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LogReaderTest {

    private static final String AUTH = "eternivity-auth", TASKS = "task-reminder-backend";

    private final FakeCommands journal = new FakeCommands();
    private final Services services = new Services("production");
    private final LogReader logs = new LogReader(journal, JsonMapper.builder().build());

    private Filter all(String level, String search, Long from, Long to) {
        return new Filter(List.of(services.get("auth"), services.get("tasks")), level, search, from, to);
    }

    @Test
    void aStackTraceStaysWithItsErrorAlsoWhenTwoAppsWriteAtOnce() {
        journal.write(1_000, AUTH, "systemd", "Started eternivity-auth.service");
        journal.app(2_000, AUTH, "ERROR", "Could not send");
        journal.app(2_000, TASKS, "WARN", "Slow answer");
        journal.write(2_001, AUTH, "java", "java.lang.IllegalStateException: no mail");
        journal.write(2_001, AUTH, "java", "\tat com.eternivity.Mail.send(Mail.java:10)");
        journal.app(3_000, AUTH, "INFO", "Later");

        Page page = logs.older(all(null, null, null, null), null, 50);
        assertThat(page.entries()).extracting(Entry::message).containsExactly("Later", "Slow answer", "Could not send", "Started eternivity-auth.service");
        Entry error = page.entries().get(2);
        assertThat(error.level()).isEqualTo("ERROR");
        assertThat(error.service()).isEqualTo("auth");
        assertThat(error.detail()).isEqualTo("java.lang.IllegalStateException: no mail\n\tat com.eternivity.Mail.send(Mail.java:10)");
        assertThat(page.next()).isNull();
        assertThat(page.complete()).isTrue();
    }

    @Test
    void pagesGoOnWhereTheLastOneStopped() {
        for (int i = 0; i < 25; i++) journal.app(i * 1000L, AUTH, "INFO", "m" + i);
        Filter filter = all(null, null, 3_000L, null);
        Page first = logs.older(filter, null, 10);
        Page second = logs.older(filter, first.next(), 10);
        Page third = logs.older(filter, second.next(), 10);
        assertThat(first.entries()).extracting(Entry::message).startsWith("m24").endsWith("m15");
        assertThat(second.entries()).extracting(Entry::message).startsWith("m14").endsWith("m5");
        assertThat(third.entries()).extracting(Entry::message).as("not before the chosen start").containsExactly("m4", "m3");
        assertThat(third.next()).isNull();
    }

    @Test
    void filtersByLevelAndByTextInTheStackTrace() {
        journal.app(1_000, AUTH, "INFO", "fine");
        journal.app(2_000, AUTH, "ERROR", "broken");
        journal.write(2_001, AUTH, "java", "Caused by: SocketTimeoutException");
        journal.app(3_000, AUTH, "WARN", "hmm");
        assertThat(logs.older(all("WARN", null, null, null), null, 50).entries()).extracting(Entry::message).containsExactly("hmm", "broken");
        assertThat(logs.older(all(null, "sockettimeout", null, null), null, 50).entries()).extracting(Entry::message).containsExactly("broken");
        assertThat(logs.older(all(null, null, 2_000L, 2_500L), null, 50).entries()).extracting(Entry::message).containsExactly("broken");
    }

    @Test
    void newLinesArriveOnceAndLateStackTraceLinesAreMarked() {
        journal.app(1_000, AUTH, "INFO", "old");
        Page start = logs.newer(all(null, null, null, null), null);
        assertThat(start.entries()).isEmpty();
        journal.app(2_000, AUTH, "ERROR", "broken");
        Page first = logs.newer(all(null, null, null, null), start.next());
        assertThat(first.entries()).extracting(Entry::message).containsExactly("broken");
        journal.write(2_001, AUTH, "java", "\tat Somewhere");
        Page second = logs.newer(all(null, null, null, null), first.next());
        assertThat(second.entries()).hasSize(1);
        assertThat(second.entries().get(0).continued()).isTrue();
        assertThat(second.entries().get(0).detail()).isEqualTo("\tat Somewhere");
        assertThat(logs.newer(all(null, null, null, null), second.next()).entries()).isEmpty();
    }

    @Test
    void allLinesOfOneRequestAreFoundByItsId() {
        journal.write(1_000, AUTH, "java", "2026-12-29T20:53:44.665+05:30 ERROR 42 --- [eternivity-auth] [nio-8080-exec-1] [7f3a91c2] c.e.a.Mail                               : Not sent");
        journal.write(1_001, AUTH, "java", "java.io.IOException: gone");
        journal.write(1_002, AUTH, "java", "2026-12-29T20:53:44.666+05:30 ERROR 42 --- [eternivity-auth] [nio-8080-exec-1] [7f3a91c2] c.e.a.c.RequestLogFilter                 : POST /api/x answered 500");
        journal.app(1_003, AUTH, "INFO", "other");
        List<Entry> found = logs.older(all(null, "7f3a91c2", null, null), null, 50).entries();
        assertThat(found).extracting(Entry::message).containsExactly("POST /api/x answered 500", "Not sent");
        assertThat(found).allMatch(e -> e.request().equals("7f3a91c2"));
        assertThat(found.get(1).source()).isEqualTo("c.e.a.Mail");
    }

    @Test
    void readsMessagesSentAsBytes() {
        journal.write(1_000, TASKS, "systemd", "bytes:Stopped \u2713");
        assertThat(logs.older(all(null, null, null, null), null, 5).entries().get(0).message()).isEqualTo("Stopped \u2713");
    }

    @Test
    void aCursorCanNotSmuggleInAnOption() {
        assertThatThrownBy(() -> logs.older(all(null, null, null, null), "x --file=/etc/passwd", 5)).isInstanceOf(ApiException.class);
        assertThat(journal.asked).isEmpty();
    }
}

package com.eternivity.admin.status;

import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/** Runs journalctl and systemctl. No shell is involved, so an argument is never anything but an argument. */
@Component
public class SystemCommands {

    public enum End { FINISHED, STOPPED, TIMED_OUT }

    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "command-timeout");
        thread.setDaemon(true);
        return thread;
    });

    /** Gives each line of output to {@code line} until it answers false, the command ends or the time is up. */
    public End run(List<String> command, Duration limit, Predicate<String> line) {
        Process process;
        try {
            process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        } catch (IOException ex) {
            throw new IllegalStateException("Could not run " + command.get(0), ex);
        }
        AtomicBoolean late = new AtomicBoolean();
        var alarm = timer.schedule(() -> { late.set(true); process.destroyForcibly(); }, limit.toMillis(), TimeUnit.MILLISECONDS);
        try (BufferedReader out = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String text; (text = out.readLine()) != null; ) {
                if (!line.test(text)) return End.STOPPED;
            }
        } catch (IOException ex) {
            if (!late.get()) throw new IllegalStateException("Could not read from " + command.get(0), ex);
        } finally {
            alarm.cancel(false);
            process.destroyForcibly();
        }
        return late.get() ? End.TIMED_OUT : End.FINISHED;
    }
}

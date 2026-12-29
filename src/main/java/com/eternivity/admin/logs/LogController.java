package com.eternivity.admin.logs;

import com.eternivity.admin.session.Activity;
import com.eternivity.admin.status.Services;
import com.eternivity.admin.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;

@RestController
public class LogController {

    private final LogReader logs;
    private final Services services;
    private final Activity activity;
    /** Reading the journal is work for the processor the apps need too: never more than two at once. */
    private final Semaphore readers = new Semaphore(2);

    public LogController(LogReader logs, Services services, Activity activity) {
        this.logs = logs;
        this.services = services;
        this.activity = activity;
    }

    @GetMapping("/api/logs")
    public LogReader.Page older(HttpServletRequest request, @AuthenticationPrincipal String userId,
                                @RequestParam(defaultValue = "all") String service, @RequestParam(required = false) String level,
                                @RequestParam(required = false) String search, @RequestParam(required = false) Long from,
                                @RequestParam(required = false) Long to, @RequestParam(required = false) String cursor,
                                @RequestParam(defaultValue = "100") int count) {
        LogReader.Filter filter = filter(service, level, search, from, to);
        if (cursor == null && request.getHeader("X-Background") == null) {
            activity.record(request, userId, "logs", service + (filter.search() == null ? "" : ", search: " + filter.search()));
        }
        return reading(() -> logs.older(filter, cursor, Math.max(1, Math.min(count, 300))));
    }

    @GetMapping("/api/logs/new")
    public LogReader.Page newer(@RequestParam(defaultValue = "all") String service, @RequestParam(required = false) String level,
                                @RequestParam(required = false) String search, @RequestParam(required = false) String cursor) {
        return reading(() -> logs.newer(filter(service, level, search, null, null), cursor));
    }

    private LogReader.Filter filter(String service, String level, String search, Long from, Long to) {
        // The database, tunnel and mailbox are shown one at a time; "all" means the apps
        List<Services.Service> chosen = "all".equals(service)
                ? services.all().stream().filter(Services.Service::app).toList() : List.of(services.get(service));
        if (level != null && !List.of("INFO", "WARN", "ERROR").contains(level)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_LEVEL", "There is no such level");
        }
        String text = search == null || search.isBlank() ? null : search.strip();
        if (text != null && text.length() > 200) throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_LONG", "Search for something shorter");
        return new LogReader.Filter(chosen, level, text, from, to);
    }

    private <T> T reading(Supplier<T> work) {
        if (!readers.tryAcquire()) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "BUSY", "The logs are being read already. Try again in a moment");
        try {
            return work.get();
        } finally {
            readers.release();
        }
    }
}

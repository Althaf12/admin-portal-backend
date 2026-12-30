package com.eternivity.admin.data;

import com.eternivity.admin.session.Activity;
import com.eternivity.admin.web.ApiException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

@RestController
public class DataController {

    private static final int MOST_CONDITIONS = 8;

    private final DataViewer viewer;
    private final Activity activity;

    public DataController(DataViewer viewer, Activity activity) {
        this.viewer = viewer;
        this.activity = activity;
    }

    @GetMapping("/api/data")
    public List<DataViewer.Database> databases() {
        return viewer.databases();
    }

    /** where: column~test~value, once for each condition. All of them must hold. */
    @GetMapping("/api/data/{database}/{table}")
    public DataViewer.Rows rows(HttpServletRequest request, @AuthenticationPrincipal String userId, @PathVariable String database, @PathVariable String table,
                                @RequestParam(required = false) String search, @RequestParam(required = false) String sort,
                                @RequestParam(defaultValue = "false") boolean descending,
                                @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "50") int size) {
        String text = search == null || search.isBlank() ? null : search.strip();
        List<DataViewer.Condition> conditions = conditions(request.getParameterValues("where"));
        if (text != null && text.length() > 200) throw new ApiException(HttpStatus.BAD_REQUEST, "TOO_LONG", "Search for something shorter");
        DataViewer.Rows rows = viewer.rows(database, table, text, conditions, sort, descending, Math.max(1, Math.min(page, 1_000_000)), Math.max(1, Math.min(size, 200)));
        if (page <= 1) {
            StringBuilder detail = new StringBuilder(database).append(", ").append(table);
            if (text != null) detail.append(", search: ").append(text);
            conditions.forEach(c -> detail.append(", ").append(c.column()).append(' ').append(c.test()).append(' ').append(c.value()));
            activity.record(request, userId, "data", detail.toString().strip());
        }
        return rows;
    }

    private static List<DataViewer.Condition> conditions(String[] asked) {
        List<DataViewer.Condition> conditions = new ArrayList<>();
        if (asked == null) return conditions;
        for (String one : asked) {
            String[] parts = one.split("~", 3);
            if (parts.length != 3 || parts[2].length() > 200 || conditions.size() == MOST_CONDITIONS) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_FILTER", "This filter can't be used");
            }
            conditions.add(new DataViewer.Condition(parts[0], parts[1], parts[2]));
        }
        return conditions;
    }
}

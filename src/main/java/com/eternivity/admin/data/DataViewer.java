package com.eternivity.admin.data;

import com.eternivity.admin.web.ApiException;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Shows the apps' tables. It signs in to the database as a viewer that can only read, and only the columns
 * db/viewer-grants.sql allows: passwords, keys, tokens and the contents of Password Vault are not among them.
 * Table and column names from the browser are only used when the database itself lists them for that viewer.
 */
@Component
public class DataViewer implements DisposableBean {

    public record Database(String id, String name, List<TableInfo> tables) {}

    /** rows is the database's own estimate. */
    public record TableInfo(String name, long rows, long bytes) {}

    /** links: where this column's value leads, or null. */
    public record Column(String name, String type, boolean key, boolean number, Link links) {}

    public record Link(String database, String table, String column) {}

    /** people: the usernames behind the user IDs on this page. */
    public record Rows(List<Column> columns, List<List<String>> rows, long total, int page, int size, String sort, boolean descending,
                       Map<String, String> people) {}

    public record Condition(String column, String test, String value) {}

    private static final Logger log = LoggerFactory.getLogger(DataViewer.class);
    static final int LONGEST = 4000;
    private static final int SECONDS = 5;
    private static final Set<String> NUMBERS = Set.of("tinyint", "smallint", "mediumint", "int", "bigint", "decimal", "float", "double", "year");
    /** Columns that hold the ID of an account. The accounts are in another database, so no foreign key says it. */
    private static final Set<String> PEOPLE = Set.of("user_id", "owner_id", "assignee_id", "completed_by", "created_by", "scorer_owner_id");
    private static final Link ACCOUNTS = new Link("auth", "users", "user_id");

    private static final Map<String, String> NAMES = new LinkedHashMap<>();
    private static final Map<String, String> SCHEMAS = new LinkedHashMap<>();
    static {
        add("auth", "Sign-in", "eternivity_auth");
        add("expense", "Expense Tracker", "expense_tracker");
        add("vault", "Password Vault", "password_vault");
        add("cricket", "Cricket Scorer", "cricket_scorer");
        add("tasks", "Task Reminder", "task_reminder");
        add("admin", "Admin portal", "eternivity_admin");
    }

    private final String suffix;
    private final HikariDataSource source;
    private final JdbcTemplate db;

    public DataViewer(@Value("${app.environment}") String environment, @Value("${app.viewer.url:}") String url,
                      @Value("${app.viewer.username:}") String username, @Value("${app.viewer.password:}") String password) {
        this.suffix = "test".equals(environment) ? "_test" : "";
        if (username.isBlank()) {
            source = null;
            db = null;
            return;
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("viewer");
        config.setJdbcUrl(url);
        config.setUsername(username);
        config.setPassword(password);
        // The apps need this database too: two questions at once, and none that takes long
        config.setMaximumPoolSize(2);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(3000);
        config.setReadOnly(true);
        config.setConnectionInitSql("SET SESSION max_statement_time = " + SECONDS);
        // The portal starts, and shows the logs, even when this login does not work
        config.setInitializationFailTimeout(-1);
        source = new HikariDataSource(config);
        db = new JdbcTemplate(source);
    }

    private static void add(String id, String name, String schema) {
        NAMES.put(id, name);
        SCHEMAS.put(id, schema);
    }

    public List<Database> databases() {
        return asking(() -> {
            Map<String, List<TableInfo>> tables = new LinkedHashMap<>();
            db.query("SELECT table_schema, table_name, table_rows, data_length + index_length FROM information_schema.tables "
                            + "WHERE table_type = 'BASE TABLE' ORDER BY table_schema, table_name",
                    row -> { tables.computeIfAbsent(row.getString(1), s -> new ArrayList<>()).add(new TableInfo(row.getString(2), row.getLong(3), row.getLong(4))); });
            return NAMES.entrySet().stream()
                    .map(e -> new Database(e.getKey(), e.getValue(), tables.getOrDefault(schema(e.getKey()), List.of())))
                    .toList();
        });
    }

    public Rows rows(String database, String table, String search, List<Condition> conditions, String sort, boolean descending, int page, int size) {
        return asking(() -> {
            String schema = schema(database);
            List<Listed> listed = columns(schema, table);
            if (listed.isEmpty()) throw new ApiException(HttpStatus.NOT_FOUND, "NO_TABLE", "There is no such table");
            Map<String, Listed> known = listed.stream().collect(Collectors.toMap(Listed::name, Function.identity()));

            List<Object> values = new ArrayList<>();
            String where = where(known, listed, search, conditions, values);
            Order order = order(known, listed, sort, descending);
            String from = " FROM " + quoted(schema) + "." + quoted(table) + where;

            long total = db.queryForObject("SELECT COUNT(*)" + from, Long.class, values.toArray());
            String shown = listed.stream().map(c -> "LEFT(" + text(c.name) + ", " + (LONGEST + 1) + ")").collect(Collectors.joining(", "));
            List<Object> all = new ArrayList<>(values);
            all.add(size);
            all.add((long) (page - 1) * size);
            List<List<String>> rows = db.query("SELECT " + shown + from + order.sql + " LIMIT ? OFFSET ?", (row, n) -> {
                List<String> cells = new ArrayList<>(listed.size());
                for (int i = 1; i <= listed.size(); i++) {
                    String cell = row.getString(i);
                    cells.add(cell != null && cell.length() > LONGEST ? cell.substring(0, LONGEST) + "…" : cell);
                }
                return cells;
            }, all.toArray());

            Map<String, Link> links = links(schema, table);
            List<Column> columns = listed.stream()
                    .map(c -> new Column(c.name, c.type, c.key, NUMBERS.contains(c.kind), link(database, table, c.name, links))).toList();
            return new Rows(columns, rows, total, page, size, order.column, order.descending, people(columns, rows));
        });
    }

    private record Listed(String name, String kind, String type, boolean key, boolean counted) {}

    private record Order(String sql, String column, boolean descending) {}

    /** What the viewer may read of this table: the database does not list the other columns. */
    private List<Listed> columns(String schema, String table) {
        return db.query("SELECT column_name, data_type, column_type, column_key, extra FROM information_schema.columns "
                        + "WHERE table_schema = ? AND table_name = ? ORDER BY ordinal_position",
                (row, n) -> new Listed(row.getString(1), row.getString(2), row.getString(3), "PRI".equals(row.getString(4)),
                        row.getString(5).contains("auto_increment")), schema, table);
    }

    private static String where(Map<String, Listed> known, List<Listed> listed, String search, List<Condition> conditions, List<Object> values) {
        List<String> parts = new ArrayList<>();
        if (search != null) {
            parts.add(listed.stream().map(c -> text(c.name) + " LIKE ? ESCAPE '!'").collect(Collectors.joining(" OR ", "(", ")")));
            values.addAll(Collections.nCopies(listed.size(), containing(search)));
        }
        for (Condition condition : conditions) {
            Listed column = known.get(condition.column);
            if (column == null) throw new ApiException(HttpStatus.BAD_REQUEST, "NO_COLUMN", "There is no such column");
            String name = quoted(column.name);
            // A word compared with a number column would otherwise count as 0 and match
            boolean asText = NUMBERS.contains(column.kind) && !condition.value.matches("-?\\d+(\\.\\d+)?");
            switch (condition.test) {
                case "contains" -> { parts.add(text(column.name) + " LIKE ? ESCAPE '!'"); values.add(containing(condition.value)); }
                case "is" -> { parts.add((asText ? text(column.name) : name) + " = ?"); values.add(condition.value); }
                case "from" -> { parts.add((asText ? text(column.name) : name) + " >= ?"); values.add(condition.value); }
                case "to" -> { parts.add((asText ? text(column.name) : name) + " <= ?"); values.add(condition.value); }
                case "empty" -> parts.add("(" + name + " IS NULL OR " + text(column.name) + " = '')");
                case "filled" -> parts.add("(" + name + " IS NOT NULL AND " + text(column.name) + " <> '')");
                default -> throw new ApiException(HttpStatus.BAD_REQUEST, "BAD_TEST", "There is no such filter");
            }
        }
        return parts.isEmpty() ? "" : " WHERE " + String.join(" AND ", parts);
    }

    /** As asked, otherwise the newest rows first where the table shows which those are. */
    private static Order order(Map<String, Listed> known, List<Listed> listed, String sort, boolean descending) {
        String column = sort;
        boolean down = descending;
        if (column != null) {
            if (!known.containsKey(column)) throw new ApiException(HttpStatus.BAD_REQUEST, "NO_COLUMN", "There is no such column");
        } else {
            Listed newest = listed.stream().filter(Listed::counted).findFirst()
                    .or(() -> listed.stream().filter(c -> "created_at".equals(c.name)).findFirst()).orElse(null);
            down = newest != null;
            column = newest != null ? newest.name : listed.stream().filter(Listed::key).findFirst().orElse(listed.get(0)).name;
        }
        // The key as well, so that no row moves to another page in between
        String first = column;
        String rest = listed.stream().filter(c -> c.key && !c.name.equals(first)).map(c -> ", " + quoted(c.name)).collect(Collectors.joining());
        return new Order(" ORDER BY " + quoted(column) + (down ? " DESC" : "") + rest, column, down);
    }

    private Map<String, Link> links(String schema, String table) {
        Map<String, String> ids = SCHEMAS.keySet().stream().collect(Collectors.toMap(this::schema, Function.identity()));
        Map<String, Link> links = new LinkedHashMap<>();
        db.query("SELECT column_name, referenced_table_schema, referenced_table_name, referenced_column_name FROM information_schema.key_column_usage "
                + "WHERE table_schema = ? AND table_name = ? AND referenced_table_name IS NOT NULL", row -> {
            String id = ids.get(row.getString(2));
            if (id != null) links.putIfAbsent(row.getString(1), new Link(id, row.getString(3), row.getString(4)));
        }, schema, table);
        return links;
    }

    private static Link link(String database, String table, String column, Map<String, Link> links) {
        if (!PEOPLE.contains(column)) return links.get(column);
        return ACCOUNTS.database.equals(database) && ACCOUNTS.table.equals(table) ? null : ACCOUNTS;
    }

    private Map<String, String> people(List<Column> columns, List<List<String>> rows) {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < columns.size(); i++) {
            if (!ACCOUNTS.equals(columns.get(i).links)) continue;
            for (List<String> row : rows) if (row.get(i) != null && !ids.contains(row.get(i))) ids.add(row.get(i));
        }
        Map<String, String> people = new LinkedHashMap<>();
        if (ids.isEmpty()) return people;
        db.query("SELECT user_id, username FROM " + quoted(schema("auth")) + ".users WHERE user_id IN (" + String.join(", ", Collections.nCopies(ids.size(), "?")) + ")",
                row -> { people.put(row.getString(1), row.getString(2)); }, ids.toArray());
        return people;
    }

    private String schema(String database) {
        String schema = SCHEMAS.get(database);
        if (schema == null) throw new ApiException(HttpStatus.NOT_FOUND, "NO_DATABASE", "There is no such database");
        return schema + suffix;
    }

    private static String quoted(String name) {
        return "`" + name.replace("`", "``") + "`";
    }

    /** Every kind of value as the text MariaDB itself would print. */
    private static String text(String column) {
        return "CAST(" + quoted(column) + " AS CHAR CHARACTER SET utf8mb4)";
    }

    private static String containing(String value) {
        return "%" + value.replace("!", "!!").replace("%", "!%").replace("_", "!_") + "%";
    }

    private <T> T asking(Supplier<T> work) {
        if (db == null) throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NOT_SET_UP", "Looking into the databases is not set up on this server yet");
        try {
            return work.get();
        } catch (DataAccessException ex) {
            int error = ex.getMostSpecificCause() instanceof SQLException sql ? sql.getErrorCode() : 0;
            if (error == 1969) {
                throw new ApiException(HttpStatus.GATEWAY_TIMEOUT, "TOO_SLOW", "This took longer than " + SECONDS + " seconds and was stopped. Narrow it down with a filter");
            }
            log.error("Looking into a database failed", ex);
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "NO_DATABASE_ANSWER", "The database did not answer. The logs of this portal say why");
        }
    }

    @Override
    public void destroy() {
        if (source != null) source.close();
    }
}

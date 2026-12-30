package com.eternivity.admin;

import com.eternivity.admin.data.DataViewer;
import com.eternivity.admin.data.DataViewer.Condition;
import com.eternivity.admin.data.DataViewer.Link;
import com.eternivity.admin.data.DataViewer.Rows;
import com.eternivity.admin.web.ApiException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** What the database pages show, and what the database itself refuses to that login. */
class DataViewerTest {

    static String url;
    static DataViewer viewer;

    @BeforeAll
    static void start() {
        url = TestDatabase.start();
        DemoData.fill(url);
        viewer = new DataViewer("production", url.replace("/admin_test", "/eternivity_admin"), DemoData.VIEWER, "viewer-test");
    }

    @AfterAll
    static void stop() {
        viewer.destroy();
    }

    @Test
    void listsTheAppsTablesAndNoOthers() {
        assertThat(viewer.databases()).extracting(DataViewer.Database::id).containsExactly("auth", "expense", "vault", "cricket", "tasks", "admin");
        assertThat(viewer.databases().get(1).tables()).extracting(DataViewer.TableInfo::name)
                .containsExactlyInAnyOrder("category_rules", "expense_receipts", "expenses", "user_expense_category", "user_preferences");
        assertThat(viewer.databases().toString()).doesNotContain("diary");
    }

    @Test
    void leavesOutEverythingSecret() {
        StringBuilder all = new StringBuilder();
        for (DataViewer.Database database : viewer.databases()) {
            for (DataViewer.TableInfo table : database.tables()) all.append(plain(database.id(), table.name()));
        }
        assertThat(all.toString()).doesNotContain("HIDDEN").doesNotContain("password_hash", "mfa_secret", "bank_statement_password", "website_url", "title=");
        assertThat(names(plain("vault", "vault_items"))).containsExactly("vault_item_id", "user_id", "status", "created_at");
        assertThat(names(plain("expense", "category_rules"))).as("keyword is not a key").contains("keyword");
        assertThat(names(plain("auth", "users"))).containsExactly("user_id", "username", "email", "created_at", "mfa_enabled");
    }

    @Test
    void theDatabaseItselfRefusesTheRest() throws SQLException {
        try (Connection c = DriverManager.getConnection(url.replace("/admin_test", "/eternivity_admin"), DemoData.VIEWER, "viewer-test"); Statement sql = c.createStatement()) {
            for (String refused : List.of("SELECT password_hash FROM eternivity_auth.users", "SELECT * FROM eternivity_auth.users",
                    "SELECT 1 FROM eternivity_auth.users WHERE mfa_secret LIKE 'H%'", "SELECT title FROM password_vault.vault_items",
                    "SELECT id FROM private_things.diary", "SELECT User FROM mysql.user", "UPDATE expense_tracker.expenses SET expense_amount = 0",
                    "DELETE FROM expense_tracker.expenses", "INSERT INTO expense_tracker.category_rules (keyword) VALUES ('x')", "DROP TABLE expense_tracker.expenses",
                    "CREATE TABLE expense_tracker.x (id INT)", "SELECT 'x' INTO OUTFILE 'x.txt'")) {
                assertThatThrownBy(() -> sql.execute(refused)).as(refused).isInstanceOf(SQLException.class).hasMessageContaining("denied");
            }
        }
    }

    @Test
    void showsPagesOfRowsNewestFirst() {
        Rows first = viewer.rows("expense", "expenses", null, List.of(), null, false, 1, 50);
        assertThat(first.total()).isEqualTo(230);
        assertThat(first.rows()).hasSize(50);
        assertThat(first.sort()).isEqualTo("expenses_id");
        assertThat(first.descending()).isTrue();
        assertThat(first.rows().get(0)).startsWith("230");
        Rows last = viewer.rows("expense", "expenses", null, List.of(), null, false, 5, 50);
        assertThat(last.rows()).hasSize(30);
        Rows cheapest = viewer.rows("expense", "expenses", null, List.of(), "expense_amount", false, 1, 1);
        assertThat(cheapest.rows().get(0).get(3)).isEqualTo("27.25");
        assertThat(viewer.rows("tasks", "tasks", null, List.of(), null, false, 1, 50).rows().get(0).get(3)).hasSize(4001).endsWith("…");
    }

    @Test
    void namesPeopleAndSaysWhereAValueLeads() {
        Rows rows = plain("expense", "expenses");
        assertThat(rows.people()).containsEntry(PortalTest.ADMIN, "owner").containsEntry(DemoData.FRIEND, "friend");
        assertThat(column(rows, "user_id").links()).isEqualTo(new Link("auth", "users", "user_id"));
        assertThat(column(rows, "user_expense_category_id").links()).isEqualTo(new Link("expense", "user_expense_category", "user_expense_category_id"));
        assertThat(column(rows, "expense_name").links()).isNull();
        assertThat(column(plain("auth", "users"), "user_id").links()).isNull();
    }

    @Test
    void searchesAndFilters() {
        assertThat(count("100%")).as("% is only a sign").isEqualTo(count("Milk"));
        assertThat(count("s_p")).isEqualTo(count("Bus_pass")).isPositive();
        assertThat(count("' OR 1=1 -- ")).isZero();
        assertThat(filtered(new Condition("user_id", "is", DemoData.FRIEND))).isEqualTo(25);
        assertThat(filtered(new Condition("expense_name", "empty", ""))).isEqualTo(38);
        assertThat(filtered(new Condition("expense_name", "filled", ""))).isEqualTo(192);
        assertThat(filtered(new Condition("expense_amount", "from", "100"), new Condition("expense_amount", "to", "120.5"))).isEqualTo(2);
        assertThat(filtered(new Condition("expense_date", "from", "2026-12-20"))).isEqualTo(9);
        assertThat(filtered(new Condition("expenses_id", "is", "abc"))).as("a word is not 0").isZero();
        assertThat(filtered(new Condition("expense_name", "contains", "etro"))).isPositive();
    }

    @Test
    void refusesNamesThatAreNotThere() {
        assertThatThrownBy(() -> plain("expense", "expenses` WHERE 1=1 -- ")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> plain("mysql", "user")).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> viewer.rows("auth", "users", null, List.of(), "password_hash", false, 1, 50)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> viewer.rows("auth", "users", null, List.of(new Condition("password_hash", "contains", "H")), null, false, 1, 50)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> filtered(new Condition("expense_name", "= 1 OR", ""))).isInstanceOf(ApiException.class);
    }

    @Test
    void saysSoWhenItIsNotSetUp() {
        assertThatThrownBy(() -> new DataViewer("test", "", "", "").databases()).isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.code()).isEqualTo("NOT_SET_UP"));
    }

    private static Rows plain(String database, String table) {
        return viewer.rows(database, table, null, List.of(), null, false, 1, 200);
    }

    private static long count(String search) {
        return viewer.rows("expense", "expenses", search, List.of(), null, false, 1, 1).total();
    }

    private static long filtered(Condition... conditions) {
        return viewer.rows("expense", "expenses", null, List.of(conditions), null, false, 1, 1).total();
    }

    private static List<String> names(Rows rows) {
        return rows.columns().stream().map(DataViewer.Column::name).toList();
    }

    private static DataViewer.Column column(Rows rows, String name) {
        return rows.columns().stream().filter(c -> c.name().equals(name)).findFirst().orElseThrow();
    }
}

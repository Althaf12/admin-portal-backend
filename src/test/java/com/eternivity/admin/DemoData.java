package com.eternivity.admin;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** Made-up tables of the apps on the throwaway database, and the viewer login with the rights that db/viewer-grants.sql writes. */
final class DemoData {

    static final String VIEWER = "eternivity_viewer";
    static final String FRIEND = "7c1d2e3f-4a5b-4c6d-8e9f-0a1b2c3d4e5f";

    private DemoData() {}

    static void fill(String url) {
        try (Connection root = DriverManager.getConnection(url, "root", ""); Statement sql = root.createStatement()) {
            // The throwaway database starts without login rules; this switches them on, with an open root for the tests
            sql.execute("FLUSH PRIVILEGES");
            for (String host : List.of("localhost", "127.0.0.1")) {
                sql.execute("CREATE OR REPLACE USER 'root'@'" + host + "' IDENTIFIED BY ''");
                sql.execute("GRANT ALL PRIVILEGES ON *.* TO 'root'@'" + host + "' WITH GRANT OPTION");
            }
            for (String schema : List.of("eternivity_auth", "expense_tracker", "password_vault", "cricket_scorer", "task_reminder", "eternivity_admin", "private_things")) {
                sql.execute("CREATE DATABASE " + schema + " CHARACTER SET utf8mb4");
            }
            sql.execute("CREATE TABLE eternivity_auth.users (user_id CHAR(36) PRIMARY KEY, username VARCHAR(50), email VARCHAR(100), password_hash VARCHAR(100), created_at TIMESTAMP, mfa_enabled TINYINT(1), mfa_secret VARCHAR(255))");
            sql.execute("INSERT INTO eternivity_auth.users VALUES ('" + PortalTest.ADMIN + "', 'owner', 'owner@example.com', 'HIDDEN-hash', '2025-12-25 00:34:32', 1, 'HIDDEN-secret'), ('"
                    + FRIEND + "', 'friend', 'friend@example.com', 'HIDDEN-hash', '2026-01-11 03:44:55', 0, NULL)");
            sql.execute("CREATE TABLE eternivity_auth.refresh_tokens (id INT AUTO_INCREMENT PRIMARY KEY, user_id CHAR(36), token_hash VARCHAR(100), expires_at TIMESTAMP NULL, device_info VARCHAR(255))");
            sql.execute("INSERT INTO eternivity_auth.refresh_tokens VALUES (1, '" + FRIEND + "', 'HIDDEN-token', '2027-01-05 10:00:00', 'Chrome on Android')");
            sql.execute("CREATE TABLE expense_tracker.user_expense_category (user_expense_category_id INT AUTO_INCREMENT PRIMARY KEY, user_id VARCHAR(100), user_expense_category_name VARCHAR(100))");
            sql.execute("INSERT INTO expense_tracker.user_expense_category VALUES (1, '" + PortalTest.ADMIN + "', 'Groceries'), (2, '" + PortalTest.ADMIN + "', 'Fuel'), (3, '" + FRIEND + "', 'Food')");
            sql.execute("CREATE TABLE expense_tracker.expenses (expenses_id INT UNSIGNED AUTO_INCREMENT PRIMARY KEY, user_id VARCHAR(100), expense_name VARCHAR(100), expense_amount DECIMAL(10,2), "
                    + "user_expense_category_id INT, last_update_tmstp TIMESTAMP NULL, expense_date DATE, "
                    + "FOREIGN KEY (user_expense_category_id) REFERENCES expense_tracker.user_expense_category (user_expense_category_id))");
            sql.execute("INSERT INTO expense_tracker.expenses (user_id, expense_name, expense_amount, user_expense_category_id, last_update_tmstp, expense_date) "
                    + "SELECT IF(seq % 9 = 0, '" + FRIEND + "', '" + PortalTest.ADMIN + "'), ELT(1 + seq % 6, 'Vegetables', 'Petrol', 'Milk 100%', 'Bakery', NULL, 'Bus_pass'), 20 + seq * 7.25, "
                    + "IF(seq % 9 = 0, 3, 1 + seq % 2), '2026-12-29 18:00:00' - INTERVAL seq HOUR, '2026-12-29' - INTERVAL seq DAY FROM seq_1_to_230");
            sql.execute("CREATE TABLE expense_tracker.expense_receipts (receipt_id INT AUTO_INCREMENT PRIMARY KEY, expenses_id INT UNSIGNED, content_type VARCHAR(50), data MEDIUMBLOB, "
                    + "FOREIGN KEY (expenses_id) REFERENCES expense_tracker.expenses (expenses_id))");
            sql.execute("CREATE TABLE expense_tracker.user_preferences (user_id VARCHAR(100) PRIMARY KEY, theme VARCHAR(10), bank_statement_password VARCHAR(255))");
            sql.execute("INSERT INTO expense_tracker.user_preferences VALUES ('" + PortalTest.ADMIN + "', 'dark', 'HIDDEN-bank')");
            sql.execute("CREATE TABLE expense_tracker.category_rules (rule_id INT AUTO_INCREMENT PRIMARY KEY, keyword VARCHAR(50))");
            sql.execute("CREATE TABLE password_vault.vault_items (vault_item_id BIGINT AUTO_INCREMENT PRIMARY KEY, user_id VARCHAR(100), title VARCHAR(200), website_url VARCHAR(200), username VARCHAR(200), "
                    + "notes_encrypted BLOB, status VARCHAR(20), created_at TIMESTAMP NULL, meta_iv VARBINARY(16), meta_algo VARCHAR(20))");
            sql.execute("INSERT INTO password_vault.vault_items VALUES (1, '" + PortalTest.ADMIN + "', 'HIDDEN-title', 'HIDDEN-site', 'HIDDEN-name', 'x', 'ACTIVE', '2026-01-02 03:04:05', 'x', 'AES')");
            sql.execute("CREATE TABLE cricket_scorer.cricket_team (team_id CHAR(36) PRIMARY KEY, owner_id VARCHAR(100), name VARCHAR(100), created_at DATETIME)");
            sql.execute("INSERT INTO cricket_scorer.cricket_team VALUES (UUID(), '" + PortalTest.ADMIN + "', 'Hyderabad Hawks', '2026-05-01 10:00:00'), (UUID(), '" + FRIEND + "', 'Night Riders', '2026-06-01 10:00:00')");
            sql.execute("CREATE TABLE task_reminder.tasks (id CHAR(36) PRIMARY KEY, user_id VARCHAR(100), title VARCHAR(200), notes TEXT, status VARCHAR(20), due_at DATETIME, created_at DATETIME)");
            sql.execute("INSERT INTO task_reminder.tasks VALUES (UUID(), '" + PortalTest.ADMIN + "', 'Renew insurance', REPEAT('Long note. ', 500), 'OPEN', '2027-01-04 09:00:00', '2026-12-28 09:00:00')");
            sql.execute("CREATE TABLE eternivity_admin.admin_authenticator (user_id CHAR(36) PRIMARY KEY, secret VARCHAR(255), created_at BIGINT)");
            sql.execute("CREATE TABLE private_things.diary (id INT PRIMARY KEY)");
            for (String host : List.of("localhost", "127.0.0.1", "localhost")) { // running it again is harmless
                sql.execute("CREATE USER IF NOT EXISTS '" + VIEWER + "'@'" + host + "' IDENTIFIED BY 'viewer-test'");
                allow(sql, host);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static void allow(Statement sql, String host) throws SQLException {
        sql.execute("SET @suffix = '', @account = '''" + VIEWER + "''@''" + host + "'''");
        String script;
        try {
            script = Files.readString(Path.of("db/viewer-grants.sql")).replaceAll("(?m)^--.*$", "");
        } catch (java.io.IOException ex) {
            throw new IllegalStateException(ex);
        }
        List<String> grants = new ArrayList<>();
        // Only the last ; of a line ends a statement; the one inside CONCAT stands between quotes
        for (String part : script.split(";\\s*(\\r?\\n|$)")) {
            if (part.isBlank()) continue;
            if (!sql.execute(part)) continue;
            try (ResultSet rows = sql.getResultSet()) {
                while (rows.next()) grants.add(rows.getString(1));
            }
        }
        for (String grant : grants) sql.execute(grant.substring(0, grant.length() - 1));
    }
}

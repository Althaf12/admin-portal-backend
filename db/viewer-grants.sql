-- Writes the statements that give the portal's viewer login what it may read, table by table and column by column.
-- MariaDB itself then refuses everything else, whatever the portal asks for. Run on the server as root, by docs' eternivity-viewer:
--   { echo "SET @suffix = '', @account = '''eternivity_viewer''@''localhost''';"; cat viewer-grants.sql; } | mariadb -N -r | mariadb
-- @suffix is what the database names end in: nothing in production, _test on the test server.
--
-- Left out: binary data, and every column whose name says it holds a password, key, token, hash or something encrypted.
-- Password Vault is the other way round: only IDs, states and times, never what people typed.
-- A new table or column can't be read until this has run again. Choose a name that this list catches for a new secret.
SET SESSION group_concat_max_len = 1000000;
SELECT statement FROM (
    SELECT 0 AS place, CONCAT('REVOKE ALL PRIVILEGES, GRANT OPTION FROM ', @account, ';') AS statement
    UNION ALL
    SELECT 1, CONCAT('GRANT SELECT (', GROUP_CONCAT(CONCAT('`', c.column_name, '`') ORDER BY c.ordinal_position SEPARATOR ', '),
                     ') ON `', c.table_schema, '`.`', c.table_name, '` TO ', @account, ';')
    FROM information_schema.columns c
    JOIN information_schema.tables t ON t.table_schema = c.table_schema AND t.table_name = c.table_name AND t.table_type = 'BASE TABLE'
    WHERE c.table_schema IN (CONCAT('eternivity_auth', @suffix), CONCAT('expense_tracker', @suffix), CONCAT('password_vault', @suffix),
                             CONCAT('cricket_scorer', @suffix), CONCAT('task_reminder', @suffix), CONCAT('eternivity_admin', @suffix))
      AND c.data_type NOT IN ('tinyblob', 'blob', 'mediumblob', 'longblob', 'binary', 'varbinary')
      AND c.column_name NOT REGEXP 'pass(word|wd|phrase)|secret|token|hash|salt|encrypted|credential|otp|cipher|(^|_)(key|enc|iv|pin)(_|$)'
      AND (c.table_schema <> CONCAT('password_vault', @suffix)
           OR c.column_name REGEXP '^(id|[a-z_]+_id|status|action_type|failed_attempts|locked_until|current_version|version_number|[a-z_]+_at|[a-z_]+_timestamp)$')
    GROUP BY c.table_schema, c.table_name
) statements ORDER BY place, statement;

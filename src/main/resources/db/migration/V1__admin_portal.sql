-- The authenticator that opens the portal. Its secret is encrypted with app.token-key.
CREATE TABLE admin_authenticator (
    user_id     CHAR(36)     NOT NULL PRIMARY KEY,
    secret      VARCHAR(255) NOT NULL,
    -- The 30-second step of the last code used, so that a code works once
    last_step   BIGINT       NOT NULL,
    created_at  BIGINT       NOT NULL
);

-- Times are milliseconds since 1970, UTC. The token itself is only in the browser's cookie.
CREATE TABLE admin_session (
    token_hash   CHAR(64)     NOT NULL PRIMARY KEY,
    user_id      CHAR(36)     NOT NULL,
    created_at   BIGINT       NOT NULL,
    last_used_at BIGINT       NOT NULL
);

CREATE TABLE admin_activity (
    id       BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    at       BIGINT       NOT NULL,
    user_id  CHAR(36)     NOT NULL,
    action   VARCHAR(40)  NOT NULL,
    detail   VARCHAR(300) NULL,
    address  VARCHAR(45)  NULL,
    device   VARCHAR(200) NULL,
    KEY idx_activity_at (at)
);

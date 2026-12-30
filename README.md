# Admin portal backend

What the owner needs to watch the Eternivity apps from anywhere: how each app and the server are doing, the logs, live and older, and what is in the
databases. It only reads.
Spring Boot 4.2 on Java 17, port 8085. The website is `admin-portal-frontend`.

## Two locks

1. An Eternivity sign-in (the `access_token` cookie from eternivity-auth) of an account listed in `admin_user_ids`.
2. A code from an authenticator entry of the portal's own, not the account's two-step sign-in. It opens a session that ends after 30 minutes
   unused, or 8 hours in any case. A code works once, and 5 wrong ones stop further tries for 15 minutes.

Registering the authenticator needs `admin_setup_key` from the server and works only while none is registered. To start over, for example with a
lost phone, delete the row in `admin_authenticator`.

Everything except `/api/health` and `/api/session` needs both. Every opening, refusal and look at the logs or a table is kept for a year in `admin_activity`.

## Where the data comes from

- Logs: the system journal, through `journalctl`. The service's user must be in the group `systemd-journal`. How far back they go is up to journald.
- State: `systemctl show`, each app's health address and private metrics port, `/proc`.
- Tables: a second database login that can only read. `db/viewer-grants.sql` writes its rights, column by column: no passwords, keys, tokens, hashes or
  encrypted values, and of Password Vault only IDs, states and times. It has to run again before a new table or column shows up; the servers do that
  when the portal starts. A question to the database is stopped after 5 seconds.
- A browser can only name the services listed in `Services`.

## Working on it

- `mvn test` starts a throwaway MariaDB.
- `mvn spring-boot:test-run` runs it with a made-up sign-in and made-up logs, and needs nothing else. The setup key is in `PortalTest`. Start the website
  with `VITE_AUTH_BASE_URL=http://localhost:8085 npm run dev`.

Settings: `db_url_admin`, `db_username`, `db_password`, `jwt_secret` (the same as auth's), `admin_user_ids`, `admin_token_key` (32 bytes, base64),
`admin_setup_key` (at least 20 characters), `admin_origin`, `admin_environment` (`production` or `test`), `db_viewer_username`, `db_viewer_password` (without them there are no database pages). Changing `admin_token_key` makes the
registered authenticator unreadable.

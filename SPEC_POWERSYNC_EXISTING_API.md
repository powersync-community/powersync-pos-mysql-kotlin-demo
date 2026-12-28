# POS App: Adding PowerSync, Keeping MySQL and the Existing API

## Purpose

Take the baseline (`main`, see `SPEC.md`) and make the terminal work offline with PowerSync, while:

- keeping MySQL as the source of truth, with the same tables
- keeping the Spring Boot API as the only write path: the mutation uploader calls the existing `POST /api/sales`
- keeping the refund rule (a sale can only be refunded once, else `409`) on the server, unchanged
- keeping the back office as plain SQL. Its changes now reach terminals through the binlog, with no Refresh

The diff is what the article walks through, so **aim for the least code that shows the idea**. Production hardening goes in one-line `// Production:` comments, not code. No test-only code in the app or server: drive tests from outside (curl, SQL, `adb`).

Two stacked branches, so each diff stays focused:

- **`powersync-backend`** (off `main`): sections 1–3. The app is unchanged and still works.
- **`powersync-android`** (off `powersync-backend`): section 4.

The PowerSync side follows the Stage 0 recipe (`recipe.md`); this spec doesn't re-decide it.

## What changes, in one table

| | Baseline (`main`) | After |
|---|---|---|
| Reads | `GET /api/products`, `GET /api/sales` | Watched queries on local SQLite |
| Writes | `POST /api/sales`; fails offline | Local write → upload queue → mutation uploader → the same `POST` |
| Back-office changes | Seen after Refresh | Binlog → PowerSync → terminal, no action needed |
| Sale and line IDs | MySQL `UUID()` | The device's `uuid()`; the API stores them |
| `sold_at` | Server time | Device time when the sale was rung up |
| Auth | RS256 + JWKS | **Unchanged.** PowerSync reads the same JWKS |
| MySQL | Plain tables | Plus GTID, a `powersync` user and (workaround) a heartbeat event. App tables unchanged |
| Infra | MySQL + API | Plus the PowerSync Service and its bucket storage (MongoDB) |

## 1. MySQL (`powersync-backend`)

- `mysql` gets `command: --server-id=1 --log-bin=mysql-bin --gtid-mode=ON --enforce-gtid-consistency=ON`. On 8.x, `binlog_format=ROW` and `binlog_row_image=FULL` are already the defaults.
- `db/powersync.sql` (the DBA's checklist, runs on an empty volume after `init.sql`, or by hand on an existing one):
  ```sql
  CREATE USER 'powersync'@'%' IDENTIFIED BY '…';
  GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'powersync'@'%';
  GRANT SELECT ON pos.* TO 'powersync'@'%';
  ```
- No changes to the app's tables: no checkpoint table, no per-table enablement.
- **Deviation (the `.env` convention):** the `powersync` user's password is a literal local-development credential, `powersync`, in both `db/powersync.sql` and `powersync/service.yaml`, and isn't in `.env`. The article quotes both lines; MySQL runs `.sql` init files as-is, so reading env would turn the DBA's SQL checklist into a shell script; and the two must match. Every other password comes from `.env`.
- **Workaround (Carl, 2026-11-27):** a `powersync_heartbeat` row updated every 5 s by a MySQL event. Without it, a device can stop applying downloads after an upload when MySQL is idle for 30 s (Service issue: the MySQL module doesn't advance the replication head for write checkpoints). Remove it once the Service is fixed.

**Acceptance criteria**
- `SELECT @@gtid_mode, @@enforce_gtid_consistency, @@log_bin, @@binlog_format, @@binlog_row_image` → `ON 1 1 ROW FULL` (`enforce_gtid_consistency` reads `ON`).
- `SHOW GRANTS FOR 'powersync'@'%'` shows exactly the two grants.

## 2. PowerSync Service (`powersync-backend`)

- `powersync`: `journeyapps/powersync-service:1.29.1`, config in `./powersync`, published on host port **8090** (8080 is often taken by other demos). Depends on `mysql` healthy, `mongo-rs-init` done, `server` started.
- `mongo` + `mongo-rs-init`: single-node replica set, as in the reference repo.
- `powersync/service.yaml`: `type: mysql`, `uri: mysql://powersync:…@mysql:3306/pos`, MongoDB storage, `client_auth.jwks_uri: http://server:8081/.well-known/jwks.json`, `audience: ["pos-api"]`.
- `powersync/sync-config.yaml` (Sync Streams, edition 3):
  - `catalog`: `SELECT * FROM products WHERE active = true`, auto-subscribed. Taking a product off sale removes it from terminals.
  - `store_sales`: `sales` and `sale_lines` `WHERE store_id = auth.parameter('store_id')`, auto-subscribed. Partitioned by the `store_id` column on each table, no JOIN.

**Acceptance criteria**
- `powersync` becomes healthy; its log shows the snapshot of the three tables, then replication from the binlog.
- An API token is accepted by `POST /sync/stream`; a garbage token gets `401`.
- The raw stream (`raw_data: true`) shows the wire formats.

## 3. Server change (`powersync-backend`)

`POST /api/sales` accepts the device's IDs and time, and is safe to repeat. Nothing else changes: no auth change, no new endpoint, `GET`s kept (the article says "your API stays").

- Request gains optional `id`, `sold_at` (ISO UTC) and a line `id`. Old app versions that don't send them still work: MySQL generates the IDs, the server's clock sets `sold_at`.
- Order inside the transaction:
  1. **If a sale with this `id` exists, return `200` before any business rule.** A retried refund must not get *"This sale was already refunded."* for itself.
  2. The refund rule, unchanged.
  3. Insert. If a concurrent copy of the same request got in first, MySQL's duplicate-key error (1062, Spring's `DuplicateKeyException`) also means "already have it": `200`.
- `// Production:` comments, not code: an ID that exists for another store or terminal (return `400`), checking `sold_at` against a wrong device clock.

**Acceptance criteria** (curl)
- Same `id` twice: `201`, then `200`. One row in `sales`, one set of lines.
- Five concurrent copies of a new `id`: one `201`, the rest `200`, one row.
- Refund `R1` of sale `S`: `201`. Retry `R1`: `200`. A new refund `R2` of `S`: `409`.
- `sold_at` 3 hours ago is stored as given (UTC).
- A request without `id`/`sold_at` behaves exactly as on `main`.

## 4. App (`powersync-android`)

- Dependency `com.powersync:core:1.16.1`; `POWERSYNC_URL = "http://10.0.2.2:8090"`.
- **Schema** (`Schema.kt`): only the columns the app reads. `products(sku, name, price real)`, `sales(terminal_id, sold_at, total real, kind, original_sale_id)`, `sale_lines(sale_id, product_id, qty integer, unit_price real)`. `DECIMAL` syncs as a number, so money columns are `real`.
- **Database:** one `PowerSyncDatabase` (`pos.db`), opened in the `Application`, `connect(endpoint = POWERSYNC_URL, authenticator = ApiAuthenticator(api), uploader = SaleUploader(api))` at startup. Works offline; keeps retrying.
- **Connection** (`Sync.kt`), split into the two SDK interfaces:
  - `ApiAuthenticator.resolveCredentials()`: the API's own token, cached in `Api`. `invalidateCredentials()` clears the cache, so the next call fetches a new token.
  - `SaleUploader.uploadMutations()`: one local transaction (a sale or refund, plus its lines) → one `POST /api/sales` with the local IDs and `sold_at`. Classification (L0.2): `2xx` applied; `401` the API client already retried with a new token, so throw and let the SDK retry; any other `4xx` rejected for good: remember the error for the banner and carry on; network error, timeout or `5xx`: throw, never complete.
- **Reads:** `db.watch(...)` for the catalog and the recent sales (same SQL shape as the API's `GET /api/sales`), collected in Compose. Remove the Refresh button, the `GET` calls and their DTOs, the load-after-write code and the "couldn't reach the server" path.
- **Writes:** one `writeTransaction` per sale: `SELECT uuid()` for the sale's ID, `uuid()` inside each line's `INSERT`, `sold_at = strftime('%Y-%m-%dT%H:%M:%fZ','now')`. A refund is one `INSERT`. No HTTP call, no error path for the network.
- **Status line** (tag `sync_status`), MAUI wording, no count: *"Offline."* / *"Offline. Changes pending."* / *"Changes pending."* (connected but uploads failing), hidden otherwise. Pending = `SELECT EXISTS(SELECT 1 FROM ps_crud)` watched.
- **Rejection banner** (tag `banner`): *"Refund not saved. This sale was already refunded."* Dismissable; only the latest kept. `// Production:` lost on restart.

## 5. Acceptance checks

Emulator(s), everything in Docker, starting from `docker compose down -v` and a fresh install. "No network" = stop `server` and `powersync` (`docker compose stop server powersync`; start them again with `docker compose start` or `up -d --no-deps`, never a plain `start powersync`, which brings its dependencies along).

1. **Online basics.** 8 products. Ring up a sale: it shows at once, uploads, MySQL has the device's IDs and `sold_at`, and the synced-back row replaces the local one without a duplicate. No `GET /api/*` in the server log.
2. **Server change shows without refresh.** `UPDATE products SET price …` → the new price on screen. Time it (5 runs: min, median, max). Also `active = FALSE` removes the product.
3. **Cold start with no network.** Stop both containers, kill and relaunch: catalog and recent sales show; status *"Offline."*
4. **Record offline.** Ring up 2 sales offline: shown at once, status *"Offline. Changes pending."*, `ps_crud` holds them (`run-as` + `sqlite3`). Reconnect: they upload in order, the line goes away, MySQL's `sold_at` = ring-up time, not upload time.
5. **Restart while offline.** As 4, with a kill and relaunch before reconnecting.
6. **Retry safety.** The curl checks in section 3.
7. **Conflict while offline.** Terminal B offline refunds sale `S`; terminal A (online) refunds `S` too. B reconnects: its upload gets the `409`, the banner says *"Refund not saved. This sale was already refunded."*, B's local refund disappears and `S` shows A's refund.
8. **Two devices.** A sale on one terminal shows on the other without any action.
9. **Screenshots** in `docs/screenshots/`: catalog and sales online, offline sale with the status line, cold start offline, the rejection banner, a price change arriving.
10. **Schema-change rehearsal.** `ALTER TABLE sale_lines ADD discount DECIMAL(10,2) NULL` on the live system; log what PowerSync does, what the client needs (`Column.real("discount")`), and how long it took.

## Out of scope

Upload-only mode, PowerSync Cloud, Room/SQLDelight, attachments, multiple stores, limiting synced sales to a date window (a `// Production:` comment in the sync config), production hardening.

# Point-of-Sale App: MySQL + Spring Boot (Kotlin) + Android (Kotlin)

## Purpose

A small, realistic **online-only** point-of-sale (POS) app:

- **Database:** MySQL 8.4 (Docker)
- **Backend:** Spring Boot 4 REST API written in Kotlin (Gradle Kotlin DSL, JDK 17), plain `JdbcClient`
- **App:** native Android in Kotlin with Jetpack Compose, one screen, running in the emulator

A terminal (an Android device at the counter) shows the store's catalog, builds a cart, and records a sale. It also lists the store's recent sales, from every terminal, and can refund one. The back office changes prices and takes products off sale with plain SQL against MySQL (no admin UI).

It is deliberately a plain REST app. It has no local database and no offline support. With the network down, the catalog can't load and a sale can't be recorded. A price change only shows after **Refresh**. Keep it that way: these gaps are what the PowerSync branches fix.

This spec is written for a coding agent. Each section ends with acceptance criteria.

### Where this goes next (context only; don't build any of it)

1. **`main` (this spec):** the online-only REST app.
2. **`powersync-backend`** (stacked on `main`): MySQL binlog/GTID, the PowerSync Service, Sync Streams, and an idempotent `POST /api/sales`. See `SPEC_POWERSYNC_EXISTING_API.md`.
3. **`powersync-android`** (stacked on `powersync-backend`): local SQLite reads and writes through the upload queue.

Some baseline choices exist only so those branches stay small. They're marked **(for later)**. Don't add anything else in anticipation of PowerSync.

## Repository layout

```
/
├── SPEC.md, README.md
├── .env.template        # Local-development settings; copy to .env (gitignored)
├── docker-compose.yml   # MySQL + the API
├── db/init.sql          # Schema and seed data (runs on an empty volume)
├── server/              # Spring Boot (Kotlin), built in Docker
└── android/             # Android app (Kotlin, Compose), its own Gradle build
```

## 1. Database

### docker-compose.yml

- Compose project name `mysql-kotlin-pos`, so it runs beside other demos.
- `mysql`: `mysql:8.4`, database `pos`, root password from `.env` (`MYSQL_ROOT_PASSWORD`, `pos` in `.env.template`; local development only), `./db/init.sql` mounted into `/docker-entrypoint-initdb.d/`, a named volume, a `mysqladmin ping` healthcheck. **No host port**: the back office uses `docker compose exec mysql mysql …`.
- `server`: built from `server/`, port **8081**, starts once `mysql` is healthy. Its signing key lives in a named volume. Compose passes it `MYSQL_ROOT_PASSWORD`; `application.properties` reads it as `${MYSQL_ROOT_PASSWORD}`.
- Every password comes from `.env` (`cp .env.template .env`). Without one, `docker compose up` stops with "Set MYSQL_ROOT_PASSWORD in .env" rather than starting with an empty password.

### db/init.sql

```sql
CREATE TABLE products (id CHAR(36) PRIMARY KEY DEFAULT (UUID()), sku, name, price DECIMAL(10,2), active BOOLEAN);
CREATE TABLE sales (id CHAR(36) PRIMARY KEY DEFAULT (UUID()), store_id CHAR(36), terminal_id VARCHAR(64),
                    sold_at DATETIME(3), total DECIMAL(10,2), kind ENUM('sale','refund'), original_sale_id CHAR(36) NULL);
CREATE TABLE sale_lines (id CHAR(36) PRIMARY KEY DEFAULT (UUID()), sale_id, store_id, product_id, qty INT, unit_price DECIMAL(10,2));
```

- `CHAR(36)` UUID keys with `DEFAULT (UUID())`, as many existing MySQL apps have. **(for later)** The device can supply its own IDs as text, and they compare equal to MySQL's.
- `DATETIME(3)` holds **UTC**. The server writes `UTC_TIMESTAMP(3)`.
- `DECIMAL(10,2)` for money, `BOOLEAN` for `active`.
- `store_id` is on `sale_lines` as well as `sales`: reporting by store doesn't need a join. **(for later)** It's also the partition key for sync.
- `unit_price` is copied onto the line at sale time. Changing a product's price never changes past sales.
- Seed: 8 products (a coffee counter) and one store, `11111111-1111-4111-8111-111111111111`. There's no stores table: the API puts every terminal in that store.

**Acceptance criteria**
- `cp .env.template .env && docker compose up -d --build` on an empty volume creates the three tables and 8 active products.
- `docker compose exec mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" pos -e "SELECT sku, price FROM products"'` lists them.
- Without `.env`, `docker compose up` fails with the "Set MYSQL_ROOT_PASSWORD in .env" message.

## 2. Server (`server/`)

Spring Boot 4.2, Kotlin, `spring-boot-starter-webmvc`, `-jdbc`, `-security-oauth2-resource-server`, MySQL Connector/J. JSON is snake_case. Errors are `{ "error": "<message>" }`.

### Auth

Stands in for real terminal enrollment (say so in a comment). A terminal makes up its ID and asks for a token; the server issues one without questions.

- RS256 tokens, signed with an RSA key generated on first start and kept in `/keys` (a named volume). Key ID `pos-api-1`.
- Claims: `sub` = terminal ID, `store_id`, `iss` = `aud` = `pos-api`, expiry 1 hour.
- `GET /.well-known/jwks.json` (anonymous) publishes the public key. **(for later)** PowerSync checks the API's own tokens against it, so auth doesn't change.
- Every other route except the token route needs `Authorization: Bearer <token>`, else `401`.

### API

| Method & path | Request | Response |
|---|---|---|
| `POST /api/auth/token` | `{ "terminal_id": "…" }` | `200 { "token", "expires_at", "store_id" }`. `400` if `terminal_id` is missing or over 64 characters |
| `GET /.well-known/jwks.json` | | `200` JWKS |
| `GET /api/products` | | `200 [{ id, sku, name, price }]`, active products by name |
| `GET /api/sales` | | `200 [{ id, terminal_id, sold_at, total, kind, original_sale_id, items, refunded }]`: the store's 20 most recent sales and refunds, newest first. `items` = sum of line quantities |
| `POST /api/sales` | `{ "kind": "sale" \| "refund", "total", "original_sale_id", "lines": [{ product_id, qty, unit_price }] }` | `201 { "id" }`. Rules below |

`POST /api/sales`, in one transaction:

1. The ID comes from MySQL (`SELECT UUID()`), the store and terminal from the token, `sold_at` from `UTC_TIMESTAMP(3)`.
2. **A sale is always accepted.** The money has changed hands.
3. **A refund** must name a sale in the same store (`404 "Sale not found."`), locked with `SELECT … FOR UPDATE` so two refunds of the same sale queue up. If that sale already has a refund: `409 { "error": "This sale was already refunded." }`. A refund has no lines.
4. Insert the sale and its lines, and return `201`.

The refund rule must survive both branches. It's the article's example of a business rule that stays on the server.

**Acceptance criteria**

```bash
API=localhost:8081
TOKEN=$(curl -s $API/api/auth/token -H 'content-type: application/json' -d '{"terminal_id":"t1"}' | jq -r .token)
AUTH="Authorization: Bearer $TOKEN"
curl -s -o /dev/null -w '%{http_code}\n' $API/api/products                         # 401
curl -s $API/.well-known/jwks.json | jq -r '.keys[0].kid'                           # pos-api-1
curl -s $API/api/products -H "$AUTH" | jq length                                    # 8
P=$(curl -s $API/api/products -H "$AUTH" | jq -r '.[0].id')
SALE=$(curl -s $API/api/sales -H "$AUTH" -H 'content-type: application/json' \
  -d "{\"kind\":\"sale\",\"total\":9.0,\"lines\":[{\"product_id\":\"$P\",\"qty\":2,\"unit_price\":4.5}]}" | jq -r .id)
curl -s $API/api/sales -H "$AUTH" | jq '.[0] | {items, total, refunded}'           # 2, 9.0, false
refund() { curl -s -o /dev/null -w '%{http_code}\n' $API/api/sales -H "$AUTH" -H 'content-type: application/json' \
  -d "{\"kind\":\"refund\",\"total\":9.0,\"original_sale_id\":\"$SALE\",\"lines\":[]}"; }
refund                                                                               # 201
refund                                                                               # 409
```

- The token header has `"alg":"RS256","kid":"pos-api-1"`; the payload has `sub`, `store_id`, `aud` = `pos-api`.
- Restarting the server keeps the key: old tokens still work.

## 3. App (`android/`)

Kotlin, Jetpack Compose (Material 3), one Activity, one screen. Ktor client (OkHttp engine) with kotlinx.serialization. No local database and no caching: the screen shows what the API last returned.

- `API_URL = "http://10.0.2.2:8081"` (the emulator's address for the host). Cleartext HTTP is allowed for `10.0.2.2` by a debug-only network security config.
- **Identity:** on first launch, make up a terminal ID (`terminal-` + 4 hex characters), keep it in `SharedPreferences`. Fetch a token on first use, keep it in memory, and on `401` fetch a new one and retry once. Keep every API call in one class, `Api`. **(for later)** The upload code calls it.

### The screen

- **Header:** "Register", the terminal ID, and a **Refresh** button.
- **Banner** (dismissable): errors, see below.
- **Catalog:** each active product with its price. Tapping one adds it to the cart.
- **Cart:** the lines, the total, **Charge $X** and **Clear**. Charge records the sale with each line's current price.
- **Recent sales:** the store's sales and refunds from every terminal: time, terminal, item count and total. A sale that isn't refunded has a **Refund** button.
- Loads on start, after each write, and on Refresh. **No polling**: a back-office price change only shows after Refresh. That's the baseline's pain point, so don't fix it.
- Test tags, with `testTagsAsResourceId` at the root so `uiautomator dump` shows them: `product-<sku>`, `cart`, `charge`, `clear`, `refresh`, `sale-<first 8 of id>`, `refund-<first 8 of id>`, `banner`.

### Errors and offline (deliberate baseline behavior)

- No network, a timeout or a 5xx: banner *"Couldn't reach the server. Check your connection and try again."* **Keep the cart**, so the cashier can press Charge again. Nothing is queued or retried.
- A 4xx: the banner shows the server's `error` text (e.g. *"This sale was already refunded."*), then the screen reloads.
- With the server stopped, launching the app shows the banner and an empty catalog.

**Acceptance criteria** (emulator, stack running)
- First launch shows 8 products and the terminal ID.
- Add 2 Lattes and a Croissant, Charge: the cart clears and the sale shows at the top of Recent sales with 3 items.
- Refund it: it shows as refunded, with the refund above it.
- Change a price with SQL: the app shows the old price until Refresh.
- Two emulators: a sale on one shows on the other after Refresh. Refunding the same sale on both: the second gets the 409 banner.
- Stop the server, Charge: the banner appears and the cart stays. Start it, Charge again: it works.

## 4. README.md

Short: prerequisites (Docker, JDK 17, the Android SDK and an emulator), `cp .env.template .env`, `docker compose up -d --build`, `cd android && ./gradlew installDebug`, back-office SQL examples.

## Out of scope (deliberately)

- Offline support of any kind: local database, cache, outbox, retries, polling.
- Client-generated IDs and device timestamps.
- Real enrollment and sign-in, more than one store, a stores table, staff accounts, tax, discounts, payments, receipts, partial refunds.
- An admin UI. SQL is the back office.
- Tests, CI, production configuration (HTTPS, secrets, key rotation).
- Any MySQL feature beyond plain tables.

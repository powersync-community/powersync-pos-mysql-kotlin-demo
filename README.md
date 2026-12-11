# POS Example: MySQL + Spring Boot (Kotlin) + Android (Kotlin)

The companion repo for the PowerSync guide *Migrating a MySQL and Kotlin App to Offline-First*. A coffee-counter point-of-sale app: a terminal shows the catalog, builds a cart, records sales and refunds, and lists the store's recent sales from every terminal.

| Branch | State |
|---|---|
| `main` | The starting point: an **online-only** REST app. MySQL 8.4, a Spring Boot API written in Kotlin, a Jetpack Compose app that calls the API for every read and write. See [SPEC.md](SPEC.md). |
| `powersync-backend` | Adds the PowerSync Service: MySQL binlog/GTID, a replication user, Sync Streams, the API's JWKS for auth, and an idempotent `POST /api/sales`. |
| `powersync-android` | Makes the app offline-first: the PowerSync Kotlin SDK, local reads, writes through the upload queue, a sync status line, and a banner for rejected writes. |

## Prerequisites

- Docker
- JDK 17
- The Android SDK with platform 37 (`sdkmanager "platforms;android-37.0"`) and an emulator. The app talks to `10.0.2.2`, the emulator's address for this computer.

## Run it

```bash
cp .env.template .env               # local-development passwords; edit if you like
docker compose up -d --build        # MySQL + the API on http://localhost:8081
cd android && ./gradlew installDebug  # with an emulator running
```

The app makes up a terminal ID on first launch. Every terminal is in the same store.

## The back office

There's no admin UI. Change the catalog with SQL, as root (the password is in `.env`, and the container already has it):

```bash
sql() { docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" pos -e "$1"' sh "$1"; }
sql "UPDATE products SET price = 4.75 WHERE sku = 'LATTE'"
sql "UPDATE products SET active = FALSE WHERE sku = 'BAGEL'"
```

On `main`, the app shows these after **Refresh**.

To start over with an empty database: `docker compose down -v`.

-- What PowerSync needs from MySQL, besides GTID mode (see docker-compose.yml).
-- Runs after init.sql on an empty volume. On an existing database, run it by hand:
--   docker compose exec -T mysql sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD"' < db/powersync.sql
CREATE USER 'powersync'@'%' IDENTIFIED BY 'powersync'; -- local development password
-- Read the binlog (replication), and snapshot the tables (SELECT). No other privileges.
GRANT REPLICATION SLAVE, REPLICATION CLIENT ON *.* TO 'powersync'@'%';
GRANT SELECT ON pos.* TO 'powersync'@'%';

-- Workaround for a PowerSync Service issue with MySQL sources: after an upload, a device waits for
-- the next change in MySQL before it applies new data, and on a quiet database it can miss that
-- signal until it reconnects. A row updated every 5 seconds keeps changes flowing.
-- Remove this once the Service fix is released.
CREATE TABLE pos.powersync_heartbeat (id INT PRIMARY KEY, beat DATETIME(3) NOT NULL);
INSERT INTO pos.powersync_heartbeat VALUES (1, UTC_TIMESTAMP(3));
CREATE EVENT pos.powersync_heartbeat ON SCHEDULE EVERY 5 SECOND
  DO UPDATE pos.powersync_heartbeat SET beat = UTC_TIMESTAMP(3) WHERE id = 1;

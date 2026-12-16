# Sensor replay

A grow bed reports readings 1 and 3. Reading 2 arrives twice after a network outage.
Has the gap closed? Which temperature should the operator see? What did the system
know before the backfill?

This Kotlin service answers all three questions from an append-only PostgreSQL table.
HTTP and MQTT share the same write path. No physical sensors are required.

## Try the outage

Use JDK 17, Maven, PostgreSQL 17 and a local MQTT broker for the integration tests.
The demo script uses Python 3. Run against a disposable database. Startup creates a
table and replaces the status function. Tests add synthetic readings under random IDs.

With PostgreSQL running locally, create an empty database named `sensor`. The defaults
are `jdbc:postgresql://127.0.0.1:5432/sensor` and user `postgres`. Set
`SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD`
as needed. Start a dedicated loopback broker, for example Mosquitto 2 in a separate
terminal with `mosquitto -p 18893`.

```sh
export MQTT_PORT=18893
mvn clean verify
java -jar target/sensor-replay-0.1.0.jar
```

In another terminal run `python3 replay.py`. Each run uses a new bed.

| Step | Latest boot/sequence | Unique readings | Open gap |
| --- | --- | ---: | --- |
| Old sample arrives | a/1 | 1 | None, measurement stale |
| Reading 3 arrives | a/3 | 2 | a/2 |
| Reading 2 arrives twice | a/3 | 3 | None |
| Controller restarts | b/1 | 4 | None |
| Replay the second step | a/3 | 2 | a/2 |

## Send a reading

POST to `/devices/{device}/readings` with JSON, or publish the same bytes to
`beds/{device}/temperature` at QoS 1. The path or topic supplies the device ID.

```json
{"boot":"a","seq":3,"measuredMs":1700000000000,"milliC":21400}
```

Device and boot IDs allow 1 to 48 ASCII letters, digits, underscores or hyphens.
Use a fresh boot ID after each restart. Sequence numbers start at 1 per boot and
fit a signed 32-bit integer. Timestamps are positive Unix milliseconds up to the
service clock. Temperatures are integers from -50000 to 100000 in thousandths
of a degree Celsius. The example is 21.4 °C.

An identical retry returns 204, as does a new reading. Changing a reading under
the same device, boot and sequence returns 409. Invalid fields return 400.
The MQTT subscriber logs and skips malformed or conflicting payloads.

## Inspect and replay

GET `/devices/{device}/status` for current state. Save the returned `through` value
and use `/devices/{device}/status?through=42` with that value to reconstruct
the history up to that accepted reading. Unknown devices and cursors return 404.

- Measurement time determines the latest temperature. Later insertion breaks ties.
- Staleness means the latest measurement is over five minutes old. The live view
  uses the database clock. Replay evaluates freshness at the selected receipt,
  so it cannot reproduce time spent waiting after that receipt.
- Gaps cover missing sequence ranges up to the highest observed number for each
  boot. A gap can close later. Silence after the last sample creates no new range.
- A transaction lock serializes writes for each device before assigning IDs.
  Otherwise an earlier ID could commit after a later cursor had already been read.
  The lock uses a hash. Collisions can make unrelated devices wait for each other.
  IDs can skip and are local to this database history. Discard saved cursors after
  replacing the database or reassigning IDs. The [status query](src/main/resources/schema.sql) computes ranges
  from adjacent readings without generating a row for each missing sample.

## Operating limits

Use synthetic data and trusted local clients. HTTP binds to loopback. The app
requires a reachable broker at startup when `MQTT_PORT` is set. If the initial
connection fails, startup fails so the service cannot silently miss live traffic.
For HTTP alone, unset `MQTT_PORT` before starting the jar. Tests require a broker
and default to port 1883. After the first connection, the subscriber reconnects
with a clean session. The controller must
buffer and resend missed readings. A broker acknowledgement alone cannot prove
storage. Replay covers accepted events only.

There is no authentication, retention policy or clock correction. Reads scan
the selected history. A larger installation should measure that cost before
choosing snapshots or a separate streaming system.

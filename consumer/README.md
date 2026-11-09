# consumer — SkiTrak aggregation + leaderboard broadcaster (A2 Part 2)

```bash
mvn clean package                       # -> target/skitrak-consumer.jar (fat jar, runs unit tests)
RABBITMQ_HOST=localhost java -jar target/skitrak-consumer.jar
curl localhost:8081/health              # UP / DEGRADED
curl localhost:8081/metrics             # counters, lag, queue depths, threads
curl 'localhost:8081/leaderboard?resort=7&day=1'   # ground-truth standings
```

| Class | Role |
|---|---|
| `ConsumerApp` | `main`: wires everything, logs a metrics line every 10 s, and installs the shutdown hook |
| `ConsumerSupervisor` | Owns the connection and the dispatch pool (10 resort channels + broadcaster + admin channel). Handles reconnection and graceful shutdown. |
| `ResortConsumer` | One per resort queue: parse → apply → batched manual ack; retry, then DLQ |
| `Aggregator` / `TopN` | Dedupe on eventId, per-skier totals, per-resort/day top-N |
| `LeaderboardBroadcaster` | Coalesced publishes of changed boards to `leaderboard.fanout` |
| `AutoScaler` | Resizes the dispatch pool from queue depth |
| `HealthServer` | `/health`, `/metrics`, `/leaderboard` (JDK HttpServer) |

| Env var | Default | Meaning |
|---|---|---|
| `RABBITMQ_HOST` / `PORT` / `USER` / `PASS` / `VHOST` | localhost / 5672 / guest / guest / `/` | Broker connection |
| `CONSUMER_THREADS`, `CONSUMER_MIN_THREADS`, `CONSUMER_MAX_THREADS` | min, 2, 10 | Dispatch pool. Set min = max for a fixed-size tuning run. |
| `PREFETCH_COUNT` | 200 | Unacked messages per resort channel |
| `ACK_BATCH_SIZE`, `ACK_FLUSH_MS` | 50, 100 | Batched acks (batch is capped at prefetch) |
| `BROADCAST_INTERVAL_MS` | 100 | Backplane publish tick (min 10) |
| `TOP_N` | 10 | Leaderboard size |
| `DEDUPE_WINDOW_PER_RESORT` | 50000 | eventIds remembered per resort |
| `MAX_RETRIES` | 3 | In-process retries before the DLQ |
| `SCALE_INTERVAL_MS`, `SCALE_UP_DEPTH`, `SCALE_DOWN_DEPTH` | 5000, 500, 50 | Auto-scaler |
| `HEALTH_PORT` | 8081 | HTTP endpoint |
| `SIMULATED_PROCESSING_MS` | 0 | **Test only.** Sleeps per message to demo a slow consumer, the scaler, or a sawtooth queue. |

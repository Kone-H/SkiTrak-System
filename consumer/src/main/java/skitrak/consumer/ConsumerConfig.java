package skitrak.consumer;

import com.rabbitmq.client.ConnectionFactory;

/**
 * Every consumer setting, read from environment variables (a system
 * property with the same name wins - handy for runs from IntelliJ).
 * The Part 4 tuning knobs are all here so a sweep needs no rebuild.
 */
public final class ConsumerConfig {

  final String host;
  final int port;
  final String username;
  final String password;
  final String virtualHost;

  /** Dispatch threads at startup. */
  final int threads;
  /** Lower / upper bound for the auto-scaler. min == max disables scaling. */
  final int minThreads;
  final int maxThreads;
  /** Unacked deliveries the broker may push to each resort channel. */
  final int prefetch;
  /** Ack every N messages with multiple=true (1 = ack each message). */
  final int ackBatchSize;
  /** Max time a processed message may wait for its batched ack. */
  final long ackFlushMs;
  /** Leaderboard size. */
  final int topN;
  /** Broadcaster tick: at most one backplane publish per resort/day per tick (min 10 ms). */
  final long broadcastIntervalMs;
  /** Event ids remembered per resort for dedupe. */
  final int dedupeWindow;
  /** In-process retries of a failing message before it is dead-lettered. */
  final int maxRetries;
  /** Port of the /health and /metrics HTTP endpoint. */
  final int healthPort;
  /** Auto-scaler: check interval and the ready-message thresholds. */
  final long scaleIntervalMs;
  final int scaleUpDepth;
  final int scaleDownDepth;
  /** TEST ONLY: extra sleep per message to emulate a slow consumer (0 = off). */
  final long simulatedProcessingMs;

  private ConsumerConfig() {
    host = get("RABBITMQ_HOST", "localhost");
    port = getInt("RABBITMQ_PORT", 5672);
    username = get("RABBITMQ_USER", "guest");
    password = get("RABBITMQ_PASS", "guest");
    virtualHost = get("RABBITMQ_VHOST", "/");

    maxThreads = Math.max(1, getInt("CONSUMER_MAX_THREADS", RabbitTopology.NUM_RESORTS));
    minThreads = Math.max(1, Math.min(maxThreads, getInt("CONSUMER_MIN_THREADS", 2)));
    threads = clamp(getInt("CONSUMER_THREADS", minThreads), minThreads, maxThreads);

    prefetch = Math.max(1, getInt("PREFETCH_COUNT", 200));
    // A batch larger than the prefetch would never fill: the broker stops
    // delivering once `prefetch` messages are unacked. Cap it.
    ackBatchSize = clamp(getInt("ACK_BATCH_SIZE", 50), 1, prefetch);
    ackFlushMs = Math.max(10, getLong("ACK_FLUSH_MS", 100));

    topN = Math.max(1, getInt("TOP_N", 10));
    broadcastIntervalMs = Math.max(10, getLong("BROADCAST_INTERVAL_MS", 100));
    dedupeWindow = Math.max(1000, getInt("DEDUPE_WINDOW_PER_RESORT", 50_000));
    maxRetries = Math.max(0, getInt("MAX_RETRIES", 3));
    healthPort = getInt("HEALTH_PORT", 8081);

    scaleIntervalMs = Math.max(1000, getLong("SCALE_INTERVAL_MS", 5000));
    scaleUpDepth = getInt("SCALE_UP_DEPTH", 500);
    scaleDownDepth = getInt("SCALE_DOWN_DEPTH", 50);
    simulatedProcessingMs = Math.max(0, getLong("SIMULATED_PROCESSING_MS", 0));
  }

  public static ConsumerConfig fromEnvironment() {
    return new ConsumerConfig();
  }

  /** Own reconnection (like server-v2's ChannelPool): library auto-recovery OFF. */
  ConnectionFactory newConnectionFactory() {
    ConnectionFactory factory = new ConnectionFactory();
    factory.setHost(host);
    factory.setPort(port);
    factory.setUsername(username);
    factory.setPassword(password);
    factory.setVirtualHost(virtualHost);
    factory.setAutomaticRecoveryEnabled(false);
    factory.setConnectionTimeout(10_000);
    factory.setRequestedHeartbeat(30);
    return factory;
  }

  @Override
  public String toString() {
    return "ConsumerConfig{broker=" + host + ":" + port + ", user=" + username
        + ", threads=" + threads + " [" + minThreads + ".." + maxThreads + "]"
        + ", prefetch=" + prefetch + ", ackBatch=" + ackBatchSize + "/" + ackFlushMs + "ms"
        + ", topN=" + topN + ", broadcastInterval=" + broadcastIntervalMs + "ms"
        + ", dedupeWindow=" + dedupeWindow + ", maxRetries=" + maxRetries
        + ", healthPort=" + healthPort
        + (simulatedProcessingMs > 0 ? ", SIMULATED_PROCESSING_MS=" + simulatedProcessingMs : "")
        + "}";
  }

  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static String get(String name, String defaultValue) {
    String value = System.getProperty(name);
    if (value == null || value.isEmpty()) {
      value = System.getenv(name);
    }
    return (value == null || value.isEmpty()) ? defaultValue : value;
  }

  private static int getInt(String name, int defaultValue) {
    try {
      return Integer.parseInt(get(name, Integer.toString(defaultValue)).trim());
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }

  private static long getLong(String name, long defaultValue) {
    try {
      return Long.parseLong(get(name, Long.toString(defaultValue)).trim());
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }
}

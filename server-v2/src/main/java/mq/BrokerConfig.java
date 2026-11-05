package mq;

import com.rabbitmq.client.ConnectionFactory;

/**
 * All RabbitMQ / channel-pool settings for server-v2, in one place.
 *
 * Every value can be set with an environment variable on the EC2 instance
 * (a system property of the same name wins, which is handy for local runs
 * from IntelliJ). Defaults assume a broker reachable on localhost with the
 * stock guest/guest account - fine for a first local test, NOT for the EC2
 * deployment: RabbitMQ refuses remote logins for guest, so on EC2 create a
 * dedicated user (see server-v2/README.md) and export RABBITMQ_HOST,
 * RABBITMQ_USER and RABBITMQ_PASS for the Tomcat process.
 */
public final class BrokerConfig {

  private final String host;
  private final int port;
  private final String username;
  private final String password;
  private final String virtualHost;
  private final int channelPoolSize;
  private final long borrowTimeoutMs;
  private final long confirmTimeoutMs;

  private BrokerConfig(String host, int port, String username, String password,
      String virtualHost, int channelPoolSize, long borrowTimeoutMs, long confirmTimeoutMs) {
    this.host = host;
    this.port = port;
    this.username = username;
    this.password = password;
    this.virtualHost = virtualHost;
    this.channelPoolSize = channelPoolSize;
    this.borrowTimeoutMs = borrowTimeoutMs;
    this.confirmTimeoutMs = confirmTimeoutMs;
  }

  public static BrokerConfig fromEnvironment() {
    return new BrokerConfig(
        get("RABBITMQ_HOST", "localhost"),
        getInt("RABBITMQ_PORT", 5672),
        get("RABBITMQ_USER", "guest"),
        get("RABBITMQ_PASS", "guest"),
        get("RABBITMQ_VHOST", "/"),
        // 32 pooled channels: enough that Tomcat request threads rarely
        // wait on borrow, small enough to stay cheap on the broker.
        // Part 4 tuning sweeps this value.
        getInt("CHANNEL_POOL_SIZE", 32),
        // How long a request thread may wait for a free channel before
        // the publish fails fast with a 503 instead of piling up.
        getLong("CHANNEL_BORROW_TIMEOUT_MS", 2000L),
        // How long a publish waits for the broker's confirm (nack/timeout
        // means the swipe is NOT acknowledged to the client).
        getLong("PUBLISH_CONFIRM_TIMEOUT_MS", 5000L));
  }

  /** Builds a factory with the client's own auto-recovery switched OFF. */
  public ConnectionFactory newConnectionFactory() {
    ConnectionFactory factory = new ConnectionFactory();
    factory.setHost(host);
    factory.setPort(port);
    factory.setUsername(username);
    factory.setPassword(password);
    factory.setVirtualHost(virtualHost);
    // The assignment requires implementing reconnection ourselves, so the
    // Java client's built-in automatic recovery stays disabled and
    // ChannelPool owns the reconnect logic (detect -> rebuild connection
    // -> rebuild the channel pool).
    factory.setAutomaticRecoveryEnabled(false);
    factory.setConnectionTimeout(10_000);
    factory.setRequestedHeartbeat(30);
    return factory;
  }

  public String getHost() { return host; }
  public int getPort() { return port; }
  public int getChannelPoolSize() { return channelPoolSize; }
  public long getBorrowTimeoutMs() { return borrowTimeoutMs; }
  public long getConfirmTimeoutMs() { return confirmTimeoutMs; }

  @Override
  public String toString() {
    // Never print the password.
    return "BrokerConfig{host=" + host + ", port=" + port + ", user=" + username
        + ", vhost=" + virtualHost + ", channelPoolSize=" + channelPoolSize
        + ", borrowTimeoutMs=" + borrowTimeoutMs + ", confirmTimeoutMs=" + confirmTimeoutMs + "}";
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
      return Integer.parseInt(get(name, Integer.toString(defaultValue)));
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }

  private static long getLong(String name, long defaultValue) {
    try {
      return Long.parseLong(get(name, Long.toString(defaultValue)));
    } catch (NumberFormatException e) {
      return defaultValue;
    }
  }
}

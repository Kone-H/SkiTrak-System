package mq;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.ShutdownSignalException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A pool of RabbitMQ channels over ONE shared connection - the core of
 * Assignment 2, Part 1.
 *
 * Why pooling is required, not optional:
 *   - an AMQP Channel is NOT thread-safe: two Tomcat request threads
 *     writing to the same channel interleave frames and corrupt it, so a
 *     channel may only ever be in one thread's hands at a time;
 *   - opening a channel per publish costs a network round trip plus
 *     broker-side state every time - far too expensive at load-test rates.
 *
 * The BlockingQueue gives the exclusion for free: borrowChannel() takes a
 * channel out of the queue (nobody else can get it), returnChannel() puts
 * it back. This is the same producer/consumer handoff the Assignment 1
 * client used for swipe events, applied to channels.
 *
 * Reconnection: a self-hosted AMQP connection can drop mid-run. The
 * connection's shutdown listener notices, and a background thread rebuilds
 * the connection AND the whole channel pool (the old channels belong to
 * the dead connection and are worthless). The client library's own
 * automatic recovery is disabled in BrokerConfig precisely so this class
 * implements that behaviour itself, as the assignment requires.
 *
 * The assignment skeleton shows a final Connection field; here the field
 * is volatile and replaceable, because reconnection means swapping in a
 * new Connection object.
 */
public class ChannelPool {

  private static final Logger logger = Logger.getLogger(ChannelPool.class.getName());
  private static final long RECONNECT_DELAY_SECONDS = 5;

  private final BrokerConfig config;
  private final ConnectionFactory factory;
  private final BlockingQueue<Channel> pool = new LinkedBlockingQueue<>();
  private final Object reconnectLock = new Object();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final AtomicBoolean reconnectScheduled = new AtomicBoolean(false);
  private final ScheduledExecutorService reconnectExecutor =
      Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "rabbitmq-reconnect");
        thread.setDaemon(true); // never keep Tomcat alive just for reconnects
        return thread;
      });

  private volatile Connection connection;

  public ChannelPool(BrokerConfig config) {
    this.config = config;
    this.factory = config.newConnectionFactory();
  }

  /**
   * Creates the connection, declares the topology and pre-creates the
   * pooled channels. If the broker is unreachable at startup this does NOT
   * throw: the servlet must still deploy (its /health endpoint is the load
   * balancer's health check), and reconnects continue in the background
   * while publishes fail fast with a 503.
   */
  public void init() {
    try {
      reconnect();
    } catch (IOException | TimeoutException e) {
      logger.log(Level.SEVERE,
          "Initial RabbitMQ connection failed: " + config + " - retrying in background", e);
      scheduleReconnect();
    }
  }

  /**
   * Takes a channel out of the pool. The channel is exclusively the
   * caller's until returnChannel() is called.
   *
   * @throws IOException if the pool is closed, if no channel becomes free
   *                     within the configured borrow timeout, or if the
   *                     broker is currently unreachable
   */
  public Channel borrowChannel() throws IOException, InterruptedException {
    if (closed.get()) {
      throw new IOException("ChannelPool is closed");
    }
    Channel channel = pool.poll(config.getBorrowTimeoutMs(), TimeUnit.MILLISECONDS);
    if (channel == null) {
      // Every pooled channel is checked out by another request thread.
      // Fail fast (the servlet turns this into a 503 and the client
      // retries) instead of letting request threads pile up unboundedly.
      throw new IOException("Timed out after " + config.getBorrowTimeoutMs()
          + " ms waiting for a free RabbitMQ channel (pool size "
          + config.getChannelPoolSize() + ")");
    }
    if (channel.isOpen()) {
      return channel;
    }
    // The pooled channel is dead - almost always because the connection
    // dropped and took every channel with it. Reconnect (which refills
    // the pool) and hand out a live channel instead.
    closeQuietly(channel);
    ensureConnected();
    Channel fresh = pool.poll(200, TimeUnit.MILLISECONDS);
    if (fresh != null && fresh.isOpen()) {
      return fresh;
    }
    if (fresh != null) {
      closeQuietly(fresh);
    }
    return newConfirmChannel(currentConnection());
  }

  /**
   * Returns a borrowed channel to the pool. Dead channels are discarded,
   * never pooled again; if the connection is still healthy a replacement
   * channel is created so the pool does not shrink over time.
   */
  public void returnChannel(Channel channel) {
    if (channel == null) {
      return;
    }
    if (closed.get()) {
      closeQuietly(channel);
      return;
    }
    if (!channel.isOpen()) {
      closeQuietly(channel);
      Connection current = connection;
      if (current != null && current.isOpen() && pool.size() < config.getChannelPoolSize()) {
        try {
          pool.offer(newConfirmChannel(current));
        } catch (IOException e) {
          logger.log(Level.WARNING, "Could not create a replacement channel", e);
        }
      }
      return;
    }
    if (!pool.offer(channel)) {
      closeQuietly(channel);
    }
  }

  /** True while a live broker connection exists. Used by monitoring/logging. */
  public boolean isConnected() {
    Connection current = connection;
    return current != null && current.isOpen();
  }

  /** Number of channels currently idle in the pool. Used by monitoring/logging. */
  public int availableChannels() {
    return pool.size();
  }

  public BrokerConfig getConfig() {
    return config;
  }

  /** Graceful shutdown: stop reconnecting, close pooled channels, then the connection. */
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    reconnectExecutor.shutdownNow();
    List<Channel> idle = new ArrayList<>();
    pool.drainTo(idle);
    for (Channel channel : idle) {
      closeQuietly(channel);
    }
    closeQuietly(connection);
    connection = null;
  }

  // ------------------------------------------------------------------
  // Reconnection internals
  // ------------------------------------------------------------------

  private void onConnectionShutdown(ShutdownSignalException cause) {
    if (closed.get() || cause.isInitiatedByApplication()) {
      return; // our own close() - nothing to recover
    }
    logger.log(Level.WARNING, "RabbitMQ connection dropped: " + cause.getMessage()
        + " - scheduling reconnect");
    scheduleReconnect();
  }

  private void scheduleReconnect() {
    if (closed.get() || !reconnectScheduled.compareAndSet(false, true)) {
      return; // already closed, or a reconnect is already pending
    }
    reconnectExecutor.schedule(() -> {
      reconnectScheduled.set(false);
      try {
        reconnect();
      } catch (IOException | TimeoutException e) {
        logger.log(Level.WARNING, "RabbitMQ reconnect failed, will retry", e);
        scheduleReconnect();
      }
    }, RECONNECT_DELAY_SECONDS, TimeUnit.SECONDS);
  }

  /**
   * (Re)builds the connection and the whole channel pool. No-op if the
   * current connection is already open. Synchronized so the shutdown
   * listener, the retry loop and a borrowing thread can never rebuild
   * on top of each other.
   */
  private void reconnect() throws IOException, TimeoutException {
    synchronized (reconnectLock) {
      if (closed.get()) {
        return;
      }
      if (connection != null && connection.isOpen()) {
        return;
      }
      // Throw away everything from the dead connection first.
      List<Channel> stale = new ArrayList<>();
      pool.drainTo(stale);
      for (Channel channel : stale) {
        closeQuietly(channel);
      }
      closeQuietly(connection);
      connection = null;

      Connection fresh = factory.newConnection();
      fresh.addShutdownListener(this::onConnectionShutdown);

      // Declare the topology on a short-lived setup channel, so every
      // instance agrees on exchange/queues/bindings (declaration is
      // idempotent - re-declaring identical topology is a no-op).
      Channel setup = fresh.createChannel();
      try {
        RabbitTopology.declareSwipeTopology(setup);
      } finally {
        closeQuietly(setup);
      }

      for (int i = 0; i < config.getChannelPoolSize(); i++) {
        pool.offer(newConfirmChannel(fresh));
      }
      connection = fresh;
      logger.info("Connected to RabbitMQ at " + config.getHost() + ":" + config.getPort()
          + " with " + config.getChannelPoolSize() + " pooled channels");
    }
  }

  private void ensureConnected() throws IOException {
    if (isConnected()) {
      return;
    }
    try {
      reconnect();
    } catch (IOException | TimeoutException e) {
      throw new IOException("RabbitMQ broker is currently unreachable", e);
    }
    if (!isConnected()) {
      throw new IOException("RabbitMQ broker is currently unreachable");
    }
  }

  private Connection currentConnection() throws IOException {
    ensureConnected();
    return connection;
  }

  private Channel newConfirmChannel(Connection conn) throws IOException {
    Channel channel = conn.createChannel();
    // Publisher confirms: the broker acks each publish, and SwipePublisher
    // waits for that ack before the servlet may return 201. Together with
    // persistent messages this is the producer half of at-least-once.
    channel.confirmSelect();
    return channel;
  }

  private static void closeQuietly(Channel channel) {
    if (channel != null) {
      try {
        channel.close();
      } catch (Exception ignored) {
        // already closed / connection gone - nothing useful to do
      }
    }
  }

  private static void closeQuietly(Connection conn) {
    if (conn != null) {
      try {
        conn.close();
      } catch (Exception ignored) {
        // already closed - nothing useful to do
      }
    }
  }
}

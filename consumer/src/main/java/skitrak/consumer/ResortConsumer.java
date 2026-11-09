package skitrak.consumer;

import com.google.gson.Gson;
import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.DefaultConsumer;
import com.rabbitmq.client.Envelope;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Consumes ONE resort queue on ONE channel - the unit of per-resort ordering.
 *
 * Ordering: the RabbitMQ Java client never runs two deliveries of the same
 * channel at the same time - a channel's deliveries are handed to the
 * dispatch thread pool one after another, in queue order. One channel per
 * resort queue therefore means a resort's swipes are applied strictly in
 * order, whatever the pool size. (Two consumers on one resort queue would
 * break that: RabbitMQ round-robins between them and they race.)
 *
 * Per delivery (the pipeline of Part 2):
 *   1. parse + validate         -> malformed = poison, dead-letter at once
 *   2. aggregator.apply()       -> dedupe on eventId, add vertical, update top-N
 *   3. top-N changed?           -> broadcaster.markDirty(resort, day)
 *   4. ack (manual, batched)    -> only AFTER the aggregation succeeded
 *
 * Failed delivery: a processing exception is retried in-process up to
 * MAX_RETRIES times with a short backoff. After that the message is
 * nack'ed with requeue=false, which the queue's dead-letter arguments route
 * to skitrak.dlq. We do NOT requeue (requeue=true) a failing message:
 * it would go back to the head of the queue and fail again forever - the
 * poison-message loop from Week 6.
 *
 * Batched ack: basicAck(tag, multiple=true) settles every message up to
 * `tag` in one frame. A batch is flushed when it reaches ACK_BATCH_SIZE, or
 * by the supervisor's flusher after ACK_FLUSH_MS so a quiet queue does not
 * leave messages unacked. The flusher runs on another thread, so all ack /
 * nack calls on this channel go through `ackLock` - never two at a time,
 * never the same tag twice (a double ack is a channel error in RabbitMQ).
 */
final class ResortConsumer extends DefaultConsumer {

  private static final Logger logger = Logger.getLogger(ResortConsumer.class.getName());

  private final String resortID;
  private final Aggregator aggregator;
  private final LeaderboardBroadcaster broadcaster;
  private final ConsumerMetrics metrics;
  private final int ackBatchSize;
  private final int maxRetries;
  private final long simulatedProcessingMs;
  private final Gson gson = new Gson();

  private final Object ackLock = new Object();
  private long highestUnackedTag = 0;   // newest processed-but-unacked delivery tag
  private int unackedCount = 0;

  ResortConsumer(Channel channel, String resortID, Aggregator aggregator,
      LeaderboardBroadcaster broadcaster, ConsumerMetrics metrics, ConsumerConfig config) {
    super(channel);
    this.resortID = resortID;
    this.aggregator = aggregator;
    this.broadcaster = broadcaster;
    this.metrics = metrics;
    this.ackBatchSize = config.ackBatchSize;
    this.maxRetries = config.maxRetries;
    this.simulatedProcessingMs = config.simulatedProcessingMs;
  }

  String getResortID() {
    return resortID;
  }

  @Override
  public void handleDelivery(String consumerTag, Envelope envelope,
      AMQP.BasicProperties properties, byte[] body) {
    long tag = envelope.getDeliveryTag();
    metrics.deliveries.incrementAndGet();

    SwipeEventMessage event;
    try {
      event = gson.fromJson(new String(body, StandardCharsets.UTF_8), SwipeEventMessage.class);
      validate(event);
    } catch (RuntimeException e) {
      // Can never succeed, however often we retry: straight to the DLQ.
      logger.warning("resort " + resortID + ": poison message (" + e.getMessage() + ") -> DLQ");
      deadLetter(tag);
      return;
    }

    if (simulatedProcessingMs > 0 && !sleepQuietly(simulatedProcessingMs)) {
      return;   // test knob only (demo of a slow consumer / the auto-scaler)
    }
    for (int attempt = 0; attempt <= maxRetries; attempt++) {
      try {
        Aggregator.Result result = aggregator.apply(event);
        if (result != Aggregator.Result.DUPLICATE) {
          metrics.recordLag(event.getTimestamp());
          metrics.countServer(event.getServerId());
        }
        if (result == Aggregator.Result.TOP_CHANGED) {
          broadcaster.markDirty(event.getResortID(), event.getDayID());
        }
        ack(tag);   // a DUPLICATE is acked too: it is already counted
        return;
      } catch (RuntimeException e) {
        metrics.retries.incrementAndGet();
        logger.log(Level.WARNING, "resort " + resortID + ": attempt " + (attempt + 1)
            + " failed for event " + event.getEventId(), e);
        if (attempt < maxRetries && !sleepQuietly(10L << attempt)) {
          return;   // interrupted (shutdown): leave unacked, the broker redelivers it
        }
      }
    }
    deadLetter(tag);
  }

  /** Flushes a partial batch; called by the supervisor's flusher and on shutdown. */
  void flushAcks() {
    synchronized (ackLock) {
      flushLocked();
    }
  }

  private void ack(long tag) {
    synchronized (ackLock) {
      highestUnackedTag = tag;
      unackedCount++;
      if (unackedCount >= ackBatchSize) {
        flushLocked();
      }
    }
  }

  private void deadLetter(long tag) {
    synchronized (ackLock) {
      // settle the earlier, successful messages first so the multiple=true
      // ack can never cover this tag
      flushLocked();
      try {
        getChannel().basicNack(tag, false, false);
        metrics.deadLettered.incrementAndGet();
      } catch (IOException | RuntimeException e) {
        logger.warning("resort " + resortID + ": nack failed (" + e.getMessage()
            + ") - the broker will redeliver the message");
      }
    }
  }

  private void flushLocked() {
    if (unackedCount == 0) {
      return;
    }
    try {
      getChannel().basicAck(highestUnackedTag, true);
    } catch (IOException | RuntimeException e) {
      // Channel/connection is gone. The unacked messages will be redelivered
      // to the new channel after reconnect; dedupe makes that harmless.
      logger.warning("resort " + resortID + ": ack failed (" + e.getMessage() + ")");
    }
    unackedCount = 0;
  }

  private static void validate(SwipeEventMessage e) {
    if (e == null) {
      throw new IllegalArgumentException("empty body");
    }
    if (isBlank(e.getEventId()) || isBlank(e.getResortID()) || isBlank(e.getDayID())
        || isBlank(e.getSkierID())) {
      throw new IllegalArgumentException("missing eventId/resortID/dayID/skierID");
    }
    if (e.getVertical() <= 0) {
      throw new IllegalArgumentException("vertical must be positive: " + e.getVertical());
    }
  }

  private static boolean isBlank(String s) {
    return s == null || s.isEmpty();
  }

  private static boolean sleepQuietly(long ms) {
    try {
      Thread.sleep(ms);
      return true;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }
}

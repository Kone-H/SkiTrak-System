package mq;

import com.rabbitmq.client.Channel;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * The RabbitMQ topology required by Assignment 2, declared from code so
 * every ingest instance and (later) the consumer agree on it exactly:
 *
 *   topic exchange  skitrak.exchange
 *   routing key     resort.{resortID}
 *   queues          resort.1 ... resort.10, one per resort
 *
 * One queue per resort is what makes the Part 2 guarantees possible:
 * consumers can own a whole resort queue (per-resort ordering) and scale
 * resort by resort.
 *
 * Both limits below exist so a dead consumer cannot grow a queue until
 * the broker runs out of memory. They are sized so the graded runs never
 * hit them: the largest test is 1M swipes spread over 10 queues, and a
 * run lasts minutes, far under the 1-hour TTL.
 *
 * IMPORTANT: the consumer application (Part 2) must declare the queues
 * with these same arguments (or declare them passively). Re-declaring a
 * queue with different arguments makes RabbitMQ close the channel with
 * PRECONDITION_FAILED.
 */
public final class RabbitTopology {

  public static final String EXCHANGE_NAME = "skitrak.exchange";
  public static final String ROUTING_KEY_PREFIX = "resort.";
  public static final int NUM_RESORTS = 10;

  /** Name of the fanout exchange used as the leaderboard backplane in Part 2. */
  public static final String LEADERBOARD_FANOUT_EXCHANGE = "leaderboard.fanout";

  static final long MESSAGE_TTL_MS = 3_600_000L;   // 1 hour
  static final int MAX_QUEUE_LENGTH = 1_000_000;   // messages per queue

  private RabbitTopology() {
    // constants + static helpers only
  }

  public static String queueNameFor(String resortID) {
    return ROUTING_KEY_PREFIX + resortID;
  }

  public static String routingKeyFor(String resortID) {
    return ROUTING_KEY_PREFIX + resortID;
  }

  /** Declares the swipe exchange, all 10 resort queues and their bindings. Idempotent. */
  public static void declareSwipeTopology(Channel channel) throws IOException {
    channel.exchangeDeclare(EXCHANGE_NAME, "topic", true);

    Map<String, Object> queueArgs = new HashMap<>();
    queueArgs.put("x-message-ttl", MESSAGE_TTL_MS);
    queueArgs.put("x-max-length", MAX_QUEUE_LENGTH);

    for (int resort = 1; resort <= NUM_RESORTS; resort++) {
      String queueName = queueNameFor(Integer.toString(resort));
      channel.queueDeclare(queueName, true, false, false, queueArgs);
      channel.queueBind(queueName, EXCHANGE_NAME, routingKeyFor(Integer.toString(resort)));
    }
  }

  /**
   * Declares the Part 2 backplane: a fanout exchange that consumers publish
   * leaderboard updates to and every ingest/WebSocket server subscribes to.
   * Declared here so producer, consumer and WebSocket servers share one
   * definition; server-v2 Part 1 does not publish to it yet.
   */
  public static void declareLeaderboardBackplane(Channel channel) throws IOException {
    channel.exchangeDeclare(LEADERBOARD_FANOUT_EXCHANGE, "fanout", true);
  }
}

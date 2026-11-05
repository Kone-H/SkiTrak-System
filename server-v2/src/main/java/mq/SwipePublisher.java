package mq;

import com.google.gson.Gson;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.MessageProperties;

import model.SwipeEventMessage;

import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;

/**
 * Publishes swipe events to the topic exchange, one borrowed channel at a
 * time. Thread-safe: instances are shared by all Tomcat request threads,
 * and thread-safety comes from the ChannelPool - each publish holds its
 * own channel exclusively between borrow and return.
 *
 * A publish only counts as successful once the broker confirms it
 * (publisher confirms on every pooled channel + a persistent delivery
 * mode), because the servlet returns 201 only after publish() returns.
 * If anything fails - no free channel, connection down, confirm timeout,
 * broker nack - publish() throws and the servlet answers 503, which the
 * Assignment 1 client already retries with exponential backoff.
 */
public class SwipePublisher {

  private final ChannelPool channelPool;
  private final Gson gson = new Gson();
  private final String serverId;

  public SwipePublisher(ChannelPool channelPool, String serverId) {
    this.channelPool = channelPool;
    this.serverId = serverId;
  }

  public void publish(SwipeEventMessage event) throws IOException, InterruptedException {
    byte[] body = gson.toJson(event).getBytes(StandardCharsets.UTF_8);
    Channel channel = channelPool.borrowChannel();
    try {
      channel.basicPublish(
          RabbitTopology.EXCHANGE_NAME,
          RabbitTopology.routingKeyFor(event.getResortID()),
          MessageProperties.PERSISTENT_TEXT_PLAIN, // survive a broker restart
          body);
      // Wait for the broker's confirm for this channel. waitForConfirmsOrDie
      // throws on a nack, on timeout, and if the channel/connection dies
      // while waiting - all of those must surface as a failed publish.
      channel.waitForConfirmsOrDie(channelPool.getConfig().getConfirmTimeoutMs());
    } catch (TimeoutException e) {
      throw new IOException(
          "Timed out waiting for broker confirm for event " + event.getEventId(), e);
    } finally {
      // Always return the channel, success or failure; the pool discards
      // it if it is no longer open.
      channelPool.returnChannel(channel);
    }
  }

  public String getServerId() {
    return serverId;
  }

  /**
   * The serverId written into every event: SERVER_ID env var / system
   * property when set (give each EC2 instance its own, e.g. ingest-1),
   * otherwise the machine's hostname.
   */
  public static String resolveServerId() {
    String configured = System.getProperty("SERVER_ID");
    if (configured == null || configured.isEmpty()) {
      configured = System.getenv("SERVER_ID");
    }
    if (configured != null && !configured.isEmpty()) {
      return configured;
    }
    try {
      return InetAddress.getLocalHost().getHostName();
    } catch (Exception e) {
      return "ingest-unknown";
    }
  }
}

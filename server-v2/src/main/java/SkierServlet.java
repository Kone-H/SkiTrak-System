import com.google.gson.Gson;
import com.google.gson.JsonSyntaxException;
import model.LiftRide;
import model.LiftVerticals;
import model.ResponseMsg;
import model.SwipeEventMessage;
import mq.SwipePublisher;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.time.Instant;
import java.util.UUID;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * A2 ingest servlet. Validation is unchanged from A1. A valid swipe is now
 * turned into a queue event and published; 201 is returned only after the
 * broker confirms it, otherwise 503 (the A1 client retries non-201s).
 */
public class SkierServlet extends HttpServlet {
  private static final Logger logger = Logger.getLogger(SkierServlet.class.getName());

  private final Gson gson = new Gson();
  private SwipePublisher publisher;

  @Override
  public void init() throws ServletException {
    publisher = (SwipePublisher) getServletContext().getAttribute(AppLifecycle.ATTR_PUBLISHER);
    if (publisher == null) {
      throw new ServletException("No SwipePublisher: is AppLifecycle registered in web.xml?");
    }
  }

  @Override
  protected void doGet(HttpServletRequest req, HttpServletResponse res)
      throws ServletException, IOException {
    res.setContentType("application/json");
    res.setCharacterEncoding("UTF-8");

    String urlPath = req.getPathInfo();
    if (urlPath == null || urlPath.isEmpty()) {
      res.setStatus(HttpServletResponse.SC_NOT_FOUND);
      res.getWriter().write(gson.toJson(new ResponseMsg("missing parameters")));
      return;
    }

    String[] urlParts = urlPath.split("/");
    if (!isUrlValid(urlParts)) {
      res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
      res.getWriter().write(gson.toJson(new ResponseMsg("invalid url")));
      return;
    }

    res.setStatus(HttpServletResponse.SC_OK);
    res.getWriter().write(gson.toJson(new ResponseMsg(String.format(
        "GET request processed for skier %s at resort %s, season %s, day %s",
        urlParts[7], urlParts[1], urlParts[3], urlParts[5]))));
  }

  @Override
  protected void doPost(HttpServletRequest req, HttpServletResponse res)
      throws ServletException, IOException {
    res.setContentType("application/json");
    res.setCharacterEncoding("UTF-8");

    String urlPath = req.getPathInfo();
    if (urlPath == null || urlPath.isEmpty()) {
      res.setStatus(HttpServletResponse.SC_NOT_FOUND);
      res.getWriter().write(gson.toJson(new ResponseMsg("missing parameters")));
      return;
    }

    String[] urlParts = urlPath.split("/");
    if (!isUrlValid(urlParts)) {
      res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
      res.getWriter().write(gson.toJson(new ResponseMsg("invalid url")));
      return;
    }

    LiftRide liftRide;
    try {
      StringBuilder jsonBody = new StringBuilder();
      BufferedReader reader = req.getReader();
      String line;
      while ((line = reader.readLine()) != null) {
        jsonBody.append(line);
      }
      liftRide = gson.fromJson(jsonBody.toString(), LiftRide.class);
    } catch (JsonSyntaxException e) {
      res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
      res.getWriter().write(gson.toJson(new ResponseMsg("invalid JSON format")));
      return;
    }

    if (liftRide == null || !isLiftRideValid(liftRide)) {
      res.setStatus(HttpServletResponse.SC_BAD_REQUEST);
      res.getWriter().write(gson.toJson(new ResponseMsg("invalid JSON body")));
      return;
    }

    String resortID = urlParts[1];
    String dayID = urlParts[5];
    String skierID = urlParts[7];

    // ---- A2: build the queue event and publish it ----
    SwipeEventMessage event = new SwipeEventMessage(
        UUID.randomUUID().toString(),                       // eventId: dedupe key
        resortID,
        dayID,
        skierID,
        String.valueOf(liftRide.getLiftID()),
        LiftVerticals.verticalFor(liftRide.getLiftID()),    // vertical lookup
        liftRide.getTime(),
        Instant.now().toString(),
        publisher.getServerId());

    try {
      publisher.publish(event);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      sendUnavailable(res, "publish interrupted, please retry");
      return;
    } catch (IOException e) {
      // Broker down, no free channel, nack or confirm timeout: NOT accepted.
      logger.log(Level.WARNING, "Publish failed for " + event.getEventId() + ": " + e.getMessage());
      sendUnavailable(res, "queue unavailable, please retry");
      return;
    }

    res.setStatus(HttpServletResponse.SC_CREATED);
    res.getWriter().write(gson.toJson(new ResponseMsg(
        "Lift ride recorded, eventId " + event.getEventId())));
  }

  private void sendUnavailable(HttpServletResponse res, String message) throws IOException {
    res.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
    res.getWriter().write(gson.toJson(new ResponseMsg(message)));
  }

  private boolean isUrlValid(String[] urlParts) {
    // Expected: /{resortID}/seasons/{seasonID}/days/{dayID}/skiers/{skierID}
    if (urlParts.length != 8) {
      return false;
    }
    if (!urlParts[2].equals("seasons") || !urlParts[4].equals("days")
        || !urlParts[6].equals("skiers")) {
      return false;
    }
    try {
      for (int i = 1; i < 8; i += 2) {
        if (Integer.parseInt(urlParts[i]) <= 0) {
          return false;
        }
      }
      return true;
    } catch (NumberFormatException e) {
      return false;
    }
  }

  private boolean isLiftRideValid(LiftRide liftRide) {
    return liftRide.getTime() >= 1 && liftRide.getTime() <= 360
        && liftRide.getLiftID() >= 1 && liftRide.getLiftID() <= 40;
  }
}
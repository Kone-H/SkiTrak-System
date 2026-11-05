package model;

/**
 * Lift -&gt; vertical drop (feet) lookup for the 40 lifts.
 *
 * Assignment 2, Part 1: on a valid swipe the ingest server looks up the
 * lift's vertical and puts it into the queue message, so consumers never
 * need this table. The data is fixed, so it lives in memory as a plain
 * array: O(1) lookup, no database, no cache invalidation problem.
 *
 * NOTE: the assignment says this table is provided in the starter repo.
 * No starter table was present in the local 6650 folders when this file
 * was written, so the values below are a deterministic stand-in set, all
 * inside the required 60-400 ft range. If the official starter table
 * turns up, replace ONLY this array - nothing else in the codebase
 * depends on the individual values.
 */
public final class LiftVerticals {

  public static final int NUM_LIFTS = 40;
  public static final int MIN_VERTICAL_FT = 60;
  public static final int MAX_VERTICAL_FT = 400;

  // Index 0 is unused so that VERTICAL_FT[liftID] works directly for
  // liftID 1..40, matching the validation range in SkierServlet.
  private static final int[] VERTICAL_FT = {
      0,
      210, 180, 320,  95, 260, 140, 385, 220,  75, 300,   // lifts  1-10
      165, 240, 355, 120, 290,  60, 195, 330, 150, 275,   // lifts 11-20
      400, 105, 235, 170, 315,  85, 250, 190, 345, 130,   // lifts 21-30
      265, 205, 370, 110, 295, 155, 225, 360,  90, 280    // lifts 31-40
  };

  private LiftVerticals() {
    // constants only
  }

  /**
   * Returns the vertical drop in feet for a lift.
   *
   * @param liftID 1..40 (already validated by SkierServlet.isLiftRideValid)
   */
  public static int verticalFor(int liftID) {
    if (liftID < 1 || liftID > NUM_LIFTS) {
      throw new IllegalArgumentException("liftID out of range 1.." + NUM_LIFTS + ": " + liftID);
    }
    return VERTICAL_FT[liftID];
  }
}

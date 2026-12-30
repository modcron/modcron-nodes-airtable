// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.node.Context;
import com.modcron.node.ContextFull;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.time.Duration;
import java.time.Instant;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * How many of a Modcron message's records were created or deleted, kept in node context between two requests.
 * The node waits there (the rate limit's turn, a 429), and a stop, a deploy or a plugin update that
 * falls in a wait puts the message back into the inbox: the node handles it again from the start. It
 * then finds this and refuses in words, instead of creating the records a second time or failing on
 * those already deleted. An update keeps nothing: made again it changes nothing more, and the rest is
 * then updated too.
 *
 * <p>Kept by message id. A message has a new id each time it is delivered to a node, so what is
 * found here always belongs to the same delivery: a message sent again on purpose finds nothing.
 *
 * <p>After a stop, a deploy or a plugin update the count is exact. After a killed server or a crash
 * it can be too low: it holds what was done before the request under way, and context is saved only
 * from time to time.
 */
final class SentSoFar {
  private SentSoFar() {}

  /** The node context key, before the message id. */
  static final String KEY = "sent:";

  /** How long it is kept for a message that never came back (a reset, a hard shutdown). */
  static final Duration KEPT = Duration.ofDays(7);

  /**
   * Refuses a message whose records were sent in part before the node was stopped; what was kept is
   * let go, as the message leaves by the error output.
   */
  static void refuseIfCut(NodeHost<?> host, Message in) throws NodeError {
    JsonNode kept = host.context(Context.Level.NODE).get(KEY + in.id());
    if (kept == null) {
      return;
    }
    forget(host, in);
    int done = kept.path("done").asInt();
    int total = kept.path("total").asInt();
    throw new NodeError(
        soFar(kept)
            + (total - done == 1
                ? ". Record " + total + " was not sent"
                : ". Records " + (done + 1) + " to " + total + " were not sent")
            // the check comes before the instruction: whoever stops reading there must have seen it
            + ", and nothing was sent again. If the server was killed or the node crashed, more may have been"
            + " sent than counted: look at the table first. To complete it, send only "
            + (total - done == 1 ? "that record." : "those records."));
  }

  /** What was done of a message before its node was stopped. */
  private static String soFar(JsonNode kept) {
    return "The node was stopped or changed, or it crashed, while it sent the records: "
        + kept.path("done").asInt()
        + " of "
        + kept.path("total").asInt()
        + " records were "
        + kept.path("past").asString("");
  }

  /**
   * Writes what was done to the node log, when the handler ends without a result or an error of its
   * own: a stop that came during a request sends the message to the error output in the engine's
   * words, which cannot say it.
   */
  static void log(NodeHost<?> host, Message in) {
    JsonNode kept = host.context(Context.Level.NODE).get(KEY + in.id());
    if (kept != null) {
      host.log().warn(soFar(kept) + " so far");
    }
  }

  /**
   * Keeps what has been sent, when more is to follow. A full context does not fail the message, half
   * of which is done: the node goes on, and only a stop before the last request would then send it
   * again from the start.
   */
  static void keep(NodeHost<?> host, Message in, String past, int done, int total) {
    ObjectNode kept = Support.F.objectNode();
    // a number: a later value must not be larger than the first, or a full context could refuse it
    kept.put("at", host.now().toEpochMilli());
    kept.put("past", past);
    kept.put("done", done);
    kept.put("total", total);
    Context node = host.context(Context.Level.NODE);
    forgetOld(host, node);
    try {
      node.set(KEY + in.id(), kept);
    } catch (ContextFull e) {
      host.log()
          .warn(
              "Context is full: that "
                  + done
                  + " of "
                  + total
                  + " records were "
                  + past
                  + " could not be remembered. If this node is stopped or changed before the last"
                  + " record is sent, all of them are sent again. Free room in the context or raise"
                  + " modcron.context.memory. "
                  + e.getMessage());
    }
  }

  static void forget(NodeHost<?> host, Message in) {
    host.context(Context.Level.NODE).delete(KEY + in.id());
  }

  /**
   * Lets go of what belongs to messages that never came back. Not as the node starts: after a long
   * stop a message that still waits in the inbox would lose it just before it is handled again.
   */
  private static void forgetOld(NodeHost<?> host, Context node) {
    Instant before = host.now().minus(KEPT);
    for (String k : node.keys()) {
      if (k.startsWith(KEY) && isBefore(node.get(k), before)) {
        node.delete(k);
      }
    }
  }

  private static boolean isBefore(JsonNode kept, Instant before) {
    return kept != null && kept.path("at").asLong(0) < before.toEpochMilli();
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Field;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.ProcessNode;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import java.time.Duration;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import tools.jackson.databind.node.ObjectNode;

/**
 * The limit test's work, run by {@link LimitTest} in a JVM of its own at 128 MB, the smallest
 * server: in a real engine with working memory sized as a server sizes it ({@link SmallServer}),
 * three at once, against a stand-in Home Assistant:
 *
 * <ul>
 *   <li>Home Assistant In hearing a burst of 30,000 state changes of 7,000 entities (more than it
 *       remembers and more than it holds back), with a rate limit of 30 s, so that only the first change of each entity is sent while the test runs;
 *   <li>the Home Assistant node's get states, answered with about 0.7 MB of states (within what a node
 *       holds: {@link MemoryEstimate#jsonText} reserves 12 times their text): it must give them all;
 *   <li>the Home Assistant node's get states, answered with 12 MB (over the 10 MB an answer may
 *       have): it must be refused in words, not cut and not an exit.
 * </ul>
 *
 * Prints what arrived; exits 0 when every entity was heard from, the medium answer was given whole
 * and the big one was refused in words; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int ENTITIES = 7_000;
  static final int CHANGES = 30_000;
  /** What a node reserves for one answer it holds as parsed JSON, besides another at its limit: about 0.7 MB of text at 12 times. */
  static final long ANSWER_RESERVE = 8_000_000;
  /** The answer's text that fits: what {@link MemoryEstimate#jsonText} reserves for it stays within {@link #ANSWER_RESERVE}. */
  static final long MEDIUM = ANSWER_RESERVE / (MemoryEstimate.jsonText(1_000) - MemoryEstimate.jsonText(0)) * 1_000;
  static final long BIG = 12_000_000;

  private TwoAtTheLimit() {}

  /** Sends one Modcron message at start. */
  @NodeType(id = "ha-limit-once", name = "Once", category = "triggers")
  public static class Once implements TriggerNode<Once.Config> {
    public record Config(@Field String note) {}

    @Override
    public void start(TriggerHost<Config> host) {
      Thread.ofVirtual().start(() -> host.emit("out", host.newMessage(host.json().objectNode())));
    }
  }

  /** Puts an error's words in the payload, for the sink, which keeps payloads only. */
  @NodeType(id = "ha-limit-words", name = "Words", category = "general")
  public static class Words implements ProcessNode<Words.Config> {
    public record Config(@Field String note) {}

    @Override
    public Outputs onMessage(Message in, NodeHost<Config> host) {
      String what = in.error() == null ? "(no error)" : in.error().what();
      return Outputs.to("out", in.withPayload(host.json().objectNode().put("refused", what).put("node", host.config().note())));
    }
  }

  public static void main(String[] args) throws Exception {
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    boolean ok;
    try (StandInHa big = new StandInHa();
        StandInHa medium = new StandInHa();
        StandInHa feed = new StandInHa()) {
      big.statesBytes = BIG;
      medium.statesBytes = MEDIUM;
      try (SmallServer server =
          SmallServer.start(HomeAssistantIn.class, HomeAssistant.class, HomeAssistantInstance.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MiB");
        server.service("feed", Rig.instance(feed));
        server.service("medium", Rig.instance(medium));
        server.service("big", Rig.instance(big));
        server.node("in", "home-assistant-in", Map.of("instance", "feed", "minSeconds", 30)).toSink("in", "out");
        for (String t : new String[] {"medium", "big"}) {
          server.node("once-" + t, "ha-limit-once", Map.of());
          server.node("get-" + t, "home-assistant", Map.of("instance", t, "operation", "get states"));
          server.node("words-" + t, "ha-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "get-" + t).toSink("get-" + t, "out");
          server.wire("get-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // all three start at once
        long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (feed.subscribed().isEmpty() && System.nanoTime() < end) {
          Thread.sleep(20);
        }
        for (int i = 0; i < CHANGES; i++) {
          String id = "sensor.e" + (i % ENTITIES);
          var before = StandInHa.stateObject(id, "" + (i / ENTITIES), Map.of("n", i), "2026-12-09T10:00:00." + String.format("%06d", i % 1_000_000) + "+00:00");
          var after = StandInHa.stateObject(id, "" + (i / ENTITIES + 1), Map.of("n", i + 1), "2026-12-09T11:00:00." + String.format("%06d", i % 1_000_000) + "+00:00");
          feed.publish(StandInHa.stateChanged(before, after));
        }
        // the held changes are sent as their windows end; wait for the two answers and for the burst to be heard
        server.awaitArrived(ENTITIES + 2, Duration.ofSeconds(120));
        Thread.sleep(2_000);
        Set<String> heard = new HashSet<>();
        long messages = 0;
        String bigSaid = "nothing";
        String mediumSaid = "nothing";
        boolean bigOk = false;
        boolean mediumOk = false;
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("entityId")) {
            messages++;
            heard.add(a.payload().path("entityId").asString());
          } else if (a.payload().has("refused")) {
            String said = a.payload().path("refused").asString();
            if (a.payload().path("node").asString().equals("big")) {
              bigSaid = "refused in words: " + said;
              // refused in words by the node's 10 MB cap or, on this small server, first by the working memory (naming the node)
              bigOk = said.contains("Home Assistant") && said.toLowerCase().contains("larger") || said.contains("get-big") && said.contains("of working memory");
            } else {
              mediumSaid = "refused: " + said;
            }
          } else if (a.payload().has("homeassistant")) {
            int n = a.payload().path("homeassistant").size();
            mediumSaid = n + " states";
            mediumOk = n > MEDIUM / 2_000;
          }
        }
        System.out.println("Home Assistant In sent " + messages + " messages for " + heard.size() + " of " + ENTITIES + " entities");
        System.out.println("The answer of 12 MB gave " + bigSaid);
        System.out.println("The answer of " + (MEDIUM / 1_000) + " KB gave " + mediumSaid);
        ok = heard.size() == ENTITIES && messages >= ENTITIES && bigOk && mediumOk;
      }
    }
    System.exit(ok ? 0 : 1);
  }
}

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
 * The limit test's work, run by {@link LimitTest} in a JVM of its own, at 512 MB (the proven floor,
 * argument {@code 512}) or at 128 MB (below the floor, argument {@code 128}): in a real engine with
 * working memory sized as a server sizes it ({@link SmallServer}), at once, against a stand-in Home
 * Assistant:
 *
 * <ul>
 *   <li>Home Assistant In hearing a burst of 30,000 state changes of 7,000 entities (more than it
 *       remembers and more than it holds back), with a rate limit of 30 s, so that only the first change of each entity is sent while the test runs;
 *   <li>the Home Assistant node's get states, answered with a few states, just under what the share
 *       holds: at 512 MB it must give them all;
 *   <li>at 512 MB also one near what the share holds alone, and one far over it (12 MB): each is given
 *       whole or refused in words, never cut and never an exit. The kit has no fixed answer cap, so there
 *       is no size at which the answer is refused whatever the memory.
 * </ul>
 *
 * Prints what arrived; exits 0 when every entity was heard from, the answers just under the share
 * were given whole (512 MB) and every answer was given or refused in words; 1 otherwise.
 */
public final class TwoAtTheLimit {
  static final int ENTITIES = 7_000;
  static final int CHANGES = 30_000;
  /** What a node reserves for one answer it holds as parsed JSON, besides another at its limit: about 0.7 MB of text at 12 times. */
  static final long ANSWER_RESERVE = 8_000_000;
  /** The answer's text that fits: what {@link MemoryEstimate#jsonText} reserves for it stays within {@link #ANSWER_RESERVE}. */
  static final long MEDIUM = ANSWER_RESERVE / (MemoryEstimate.jsonText(1_000) - MemoryEstimate.jsonText(0)) * 1_000;
  static final long BIG = 12_000_000;
  /** At 512 MB: just under the share (64 MB, however many times the answer's text the node is charged), and near what it holds alone. */
  static final long UNDER_512 = 1_000_000;
  static final long NEAR_512 = 2_000_000;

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

  /** One get states: its stand-in's answer size, and whether it must be given whole. */
  private record Get(String name, long bytes, boolean mustGive) {}

  public static void main(String[] args) throws Exception {
    boolean at512 = args.length > 0 && args[0].equals("512");
    System.out.println("Heap: " + (Runtime.getRuntime().maxMemory() >> 20) + " MB");
    java.util.List<Get> gets =
        at512
            ? java.util.List.of(new Get("under", UNDER_512, true), new Get("near", NEAR_512, false), new Get("big", BIG, false))
            : java.util.List.of(new Get("medium", MEDIUM, false), new Get("big", BIG, false));
    boolean ok;
    java.util.Map<String, StandInHa> stands = new java.util.LinkedHashMap<>();
    try (StandInHa feed = new StandInHa()) {
      for (Get g : gets) {
        StandInHa s = new StandInHa();
        s.statesBytes = g.bytes();
        stands.put(g.name(), s);
      }
      try (SmallServer server =
          SmallServer.start(HomeAssistantIn.class, HomeAssistant.class, HomeAssistantInstance.class, Once.class, Words.class)) {
        System.out.println("Working memory: " + (server.workBytes() >> 20) + " MB");
        server.service("feed", Rig.instance(feed));
        server.node("in", "home-assistant-in", Map.of("instance", "feed", "minSeconds", 30)).toSink("in", "out");
        for (Get g : gets) {
          String t = g.name();
          server.service(t, Rig.instance(stands.get(t)));
          server.node("once-" + t, "ha-limit-once", Map.of());
          server.node("get-" + t, "home-assistant", Map.of("instance", t, "operation", "get states"));
          server.node("words-" + t, "ha-limit-words", Map.of("note", t));
          server.wire("once-" + t, "out", "get-" + t).toSink("get-" + t, "out");
          server.wire("get-" + t, "error", "words-" + t).toSink("words-" + t, "out");
        }
        server.deploy(); // all start at once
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
        // the held changes are sent as their windows end; wait for every answer and for the burst to be heard
        server.awaitArrived(ENTITIES + gets.size(), Duration.ofSeconds(120));
        Thread.sleep(2_000);
        Set<String> heard = new HashSet<>();
        long messages = 0;
        Map<String, String> said = new java.util.LinkedHashMap<>();
        Map<String, Boolean> fine = new java.util.LinkedHashMap<>();
        for (Get g : gets) {
          said.put(g.name(), "nothing");
          fine.put(g.name(), false);
        }
        for (SmallServer.Arrived a : server.arrived()) {
          if (a.payload().has("entityId")) {
            messages++;
            heard.add(a.payload().path("entityId").asString());
          } else if (a.payload().has("refused")) {
            String name = a.payload().path("node").asString();
            String words = a.payload().path("refused").asString();
            said.put(name, "refused in words: " + words);
            boolean mustGive = gets.stream().anyMatch(g -> g.name().equals(name) && g.mustGive());
            // words that say what is wrong and name the working memory: a refusal is as good as an answer where the
            // share cannot hold it, but never a fixed size cap ("larger than ...") and never an exit
            fine.put(name, !mustGive && words.contains("working memory") && !words.contains("larger than") && !words.contains("OutOfMemory"));
          } else if (a.payload().has("homeassistant")) {
            // the answer's size says which get it was
            int n = a.payload().path("homeassistant").size();
            String name = gets.stream().min(java.util.Comparator.comparingLong(g -> Math.abs(g.bytes() / 1_000 - n))).get().name();
            said.put(name, n + " states");
            fine.put(name, n > gets.stream().filter(g -> g.name().equals(name)).findFirst().get().bytes() / 2_000);
          }
        }
        System.out.println("Home Assistant In sent " + messages + " messages for " + heard.size() + " of " + ENTITIES + " entities");
        boolean answers = true;
        for (Get g : gets) {
          System.out.println("The answer of " + (g.bytes() / 1_000) + " KB gave " + said.get(g.name()));
          answers &= fine.get(g.name());
        }
        ok = heard.size() == ENTITIES && messages >= ENTITIES && answers;
      } finally {
        stands.values().forEach(StandInHa::close);
      }
    }
    System.exit(ok ? 0 : 1);
  }
}

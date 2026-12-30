// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

/** Harnesses for the two node types on the stand-in Home Assistant, and waiting in real time. */
final class Rig {
  private Rig() {}

  static HomeAssistantInstance instance(StandInHa ha) {
    return new HomeAssistantInstance(ha.url(), StandInHa.TOKEN, false);
  }

  /** A harness for Home Assistant In with the service "ha". */
  static NodeHarness.Builder in(StandInHa ha, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("instance", "ha");
    c.putAll(config);
    return NodeHarness.of(HomeAssistantIn.class).config(c).service("ha", instance(ha));
  }

  /** A harness for the Home Assistant node with the service "ha". */
  static NodeHarness.Builder node(StandInHa ha, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("instance", "ha");
    c.putAll(config);
    return NodeHarness.of(HomeAssistant.class).config(c).service("ha", instance(ha));
  }

  /** Waits, in real time, until done. The bound only says that it happens at all. */
  static void until(String what, BooleanSupplier done) {
    until(what, done, null);
  }

  static void until(String what, BooleanSupplier done, java.util.function.Supplier<Object> evidence) {
    long end = System.nanoTime() + Duration.ofSeconds(60).toNanos();
    while (!done.getAsBoolean()) {
      if (System.nanoTime() > end) {
        throw new AssertionError("Not done within 60 s: " + what + (evidence == null ? "" : " | " + evidence.get()));
      }
      sleep(10);
    }
  }

  /** Waits until the node has raised an alarm, and gives its words. */
  static String alarm(NodeHarness h) {
    until("an alarm", () -> h.alarm() != null);
    return h.alarm().text();
  }

  /**
   * Waits until the node itself has taken the answer to each subscription the stand-in has given
   * (it says "Listening to Home Assistant"): before that a dropped connection is a different case.
   */
  static void heard(NodeHarness h, StandInHa ha) {
    until(
        "the node heard the answers to its subscriptions",
        () -> h.log().stream().filter(l -> l.startsWith("Listening to Home Assistant")).count() >= ha.allWs.stream().filter(w -> w.subscription >= 0).count());
  }

  /** Waits until the node has a subscription at the stand-in. */
  static void listening(StandInHa ha, int connections) {
    until("the node subscribed (" + connections + ")", () -> ha.subscribed().size() == connections);
  }

  static List<Message> out(NodeHarness h) {
    return h.received("out");
  }

  static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }

  /** Lets what is in flight arrive: a short real pause. */
  static void settle() {
    sleep(300);
  }
}

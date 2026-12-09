// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.nodes.homeassistant.Limiter.Verdict;
import org.junit.jupiter.api.Test;

class LimiterTest {

  @Test
  void theFirstIsSentTheRestAreMergedAndTheLatestIsSentWhenTheWindowEnds() {
    Limiter l = new Limiter(1000);
    assertThat(l.offer("a", "1", 0, "f1", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", "2", 100, "f2", true)).isEqualTo(Verdict.HELD);
    assertThat(l.offer("a", "3", 200, "f3", true)).isEqualTo(Verdict.HELD);
    assertThat(l.due(999)).isEmpty();
    var due = l.due(1000);
    assertThat(due).hasSize(1);
    assertThat(due.getFirst().frame()).isEqualTo("f3");
    assertThat(due.getFirst().merged()).isEqualTo(1);
    assertThat(l.heldCount()).isZero();
    assertThat(l.heldChars()).isZero();
    // the release counted as a send: the next change waits for a new window
    assertThat(l.offer("a", "4", 1500, "f4", true)).isEqualTo(Verdict.HELD);
    assertThat(l.due(2000)).hasSize(1);
    assertThat(l.offer("a", "5", 5000, "f5", true)).isEqualTo(Verdict.SEND);
  }

  @Test
  void whatIsSavedIsTheLastChangeSentNeverOneMerelyHeld() {
    Limiter l = new Limiter(1000);
    assertThat(l.offer("a", "1", 0, "f1", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", "2", 10, "f2", true)).isEqualTo(Verdict.HELD);
    assertThat(l.snapshot(10)).containsExactly(java.util.Map.entry("a", Limiter.hash("1")));
    // a restart forgets what was held; the entity's stamp is the one sent, so the catch-up sees a change
    Limiter after = new Limiter(1000);
    after.restore("a", Limiter.hash("1"));
    assertThat(after.offer("a", "2", 0, "f2", true)).isEqualTo(Verdict.SEND);
    // once the held one is sent it is what is saved
    l.due(1000);
    assertThat(l.snapshot(10)).containsExactly(java.util.Map.entry("a", Limiter.hash("2")));
  }

  @Test
  void aChangeTheFlowRefusedIsNotSavedAsSentAndCanBeSentAgain() {
    Limiter l = new Limiter(0);
    assertThat(l.offer("a", "1", 0, "f", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", "2", 1, "f", true)).isEqualTo(Verdict.SEND);
    l.refused("a"); // the flow did not take 2
    assertThat(l.snapshot(10)).containsExactly(java.util.Map.entry("a", Limiter.hash("1")));
    assertThat(l.offer("a", "2", 2, "f", true)).isEqualTo(Verdict.SEND); // not taken for a repeat
    Limiter first = new Limiter(0);
    assertThat(first.offer("b", "1", 0, "f", true)).isEqualTo(Verdict.SEND);
    first.refused("b");
    assertThat(first.snapshot(10)).isEmpty();
    assertThat(first.offer("b", "1", 1, "f", true)).isEqualTo(Verdict.SEND);
  }

  @Test
  void entitiesAreLimitedEachOnItsOwn() {
    Limiter l = new Limiter(1000);
    assertThat(l.offer("a", "1", 0, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("b", "1", 10, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", "2", 20, "x", true)).isEqualTo(Verdict.HELD);
  }

  @Test
  void theSameStampTwiceIsARepeat() {
    Limiter l = new Limiter(0);
    assertThat(l.offer("a", "t1", 0, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", "t1", 1, "x", true)).isEqualTo(Verdict.REPEAT);
    assertThat(l.offer("a", "t2", 2, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", null, 3, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("a", null, 4, "x", true)).isEqualTo(Verdict.SEND);
  }

  @Test
  void noLimitSendsEverything() {
    Limiter l = new Limiter(0);
    for (int i = 0; i < 100; i++) {
      assertThat(l.offer("a", "" + i, 0, "x", false)).isEqualTo(Verdict.SEND);
    }
  }

  @Test
  void whatIsHeldIsBoundedByCountAndByCharactersAndIsRefusedNotGrown() {
    Limiter l = new Limiter(1000, 100, 3, 50);
    for (String e : new String[] {"a", "b", "c", "d"}) {
      assertThat(l.offer(e, "1", 0, "x", true)).isEqualTo(Verdict.SEND);
    }
    assertThat(l.offer("a", "2", 1, "xx", true)).isEqualTo(Verdict.HELD);
    assertThat(l.offer("b", "2", 1, "xx", true)).isEqualTo(Verdict.HELD);
    assertThat(l.offer("c", "2", 1, "xx", true)).isEqualTo(Verdict.HELD);
    assertThat(l.offer("d", "2", 1, "xx", true)).isEqualTo(Verdict.DROPPED); // three are held
    assertThat(l.offer("a", "3", 2, "x".repeat(40), true)).isEqualTo(Verdict.HELD); // replaces its own
    assertThat(l.heldCount()).isEqualTo(3);
    Limiter small = new Limiter(1000, 100, 100, 50);
    assertThat(small.offer("a", "1", 0, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(small.offer("a", "2", 1, "x".repeat(51), true)).isEqualTo(Verdict.DROPPED);
    Limiter none = new Limiter(1000);
    assertThat(none.offer("a", "1", 0, "x", false)).isEqualTo(Verdict.SEND);
    assertThat(none.offer("a", "2", 1, "x", false)).isEqualTo(Verdict.DROPPED); // no memory was given
  }

  @Test
  void entitiesRememberedAreBoundedAndOnesHoldingAChangeAreKept() {
    Limiter l = new Limiter(1000, 10, 100, 1000);
    assertThat(l.offer("keep", "1", 0, "x", true)).isEqualTo(Verdict.SEND);
    assertThat(l.offer("keep", "2", 1, "x", true)).isEqualTo(Verdict.HELD);
    for (int i = 0; i < 1000; i++) {
      l.offer("e" + i, "1", 2, "x", true);
    }
    assertThat(l.entities()).isLessThanOrEqualTo(10);
    assertThat(l.due(5000)).extracting(Limiter.Due::entity).contains("keep");
  }

  @Test
  void aGlobWalksOnceAndAMonsterPatternIsStillFast() {
    assertThat(Glob.match("sensor.*_power", "sensor.oven_power")).isTrue();
    assertThat(Glob.match("sensor.*_power", "sensor.oven_energy")).isFalse();
    assertThat(Glob.match("*.hall_*", "light.hall_ceiling")).isTrue();
    assertThat(Glob.match("l?ght.a", "light.a")).isTrue();
    assertThat(Glob.match("*", "x")).isTrue();
    long t = System.nanoTime();
    assertThat(Glob.match("*a*a*a*a*a*a*a*a*a*a*a*a*b", "a".repeat(255))).isFalse();
    assertThat(System.nanoTime() - t).isLessThan(50_000_000L);
    assertThat(Glob.of(java.util.List.of("Light.*")).matches("light.kitchen")).isTrue();
    assertThat(Glob.of(java.util.List.of()).matches("anything.at_all")).isTrue();
    assertThat(Glob.problem("light.kitchen")).isNull();
    assertThat(Glob.problem("Light Kitchen")).contains("is not an entity id");
  }
}

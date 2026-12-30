// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

class HomeAssistantInTest {
  StandInHa ha;

  @BeforeEach
  void stand() throws Exception {
    ha = new StandInHa();
  }

  @AfterEach
  void close() {
    ha.close();
  }

  static ObjectNode light(String id, String state, int brightness, String at) {
    return StandInHa.stateObject(id, state, Map.of("brightness", brightness, "friendly_name", id), at);
  }

  static String at(int second) {
    return String.format("2026-12-09T10:00:%02d.000000+00:00", second);
  }

  static List<String> ids(NodeHarness h) {
    return Rig.out(h).stream().map(m -> m.payload().path("entityId").asString()).toList();
  }

  @Test
  void aServiceWithNoAccessTokenYetIsNotSetUpYetInTheStatusNoAlarmAndListensOnceItHasOne() {
    NodeHarness.Builder b =
        Rig.in(ha, Map.of("entities", List.of("light.kitchen"))).service("ha", new HomeAssistantInstance(ha.url(), "", false));
    try (NodeHarness h = b.start()) {
      Rig.until("the status", () -> h.report().statusText() != null);
      assertThat(h.report().statusText()).isEqualTo("Home Assistant is not set up yet: the service 'ha' needs its access token.");
      assertThat(h.alarm()).isNull();
      assertThat(h.report().crashes()).isZero();
      b.service("ha", Rig.instance(ha));
      // the first wait before the next look
      h.advance(Duration.ofSeconds(5));
      Rig.listening(ha, 1);
      // the stand-in has the subscription before the node has its answer
      Rig.heard(h, ha);
      Rig.until("the status is cleared", () -> h.report().statusText() == null);
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void aStateChangeBecomesOneMessageWithEverythingAboutIt() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.kitchen"))).start()) {
      Rig.listening(ha, 1);
      ha.publish(StandInHa.stateChanged(light("light.kitchen", "off", 0, at(1)), light("light.kitchen", "on", 200, at(2))));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
      JsonNode p = Rig.out(h).getFirst().payload();
      assertThat(p.path("kind").asString()).isEqualTo("state_changed");
      assertThat(p.path("entityId").asString()).isEqualTo("light.kitchen");
      assertThat(p.path("domain").asString()).isEqualTo("light");
      assertThat(p.path("state").asString()).isEqualTo("on");
      assertThat(p.path("previousState").asString()).isEqualTo("off");
      assertThat(p.path("attributes").path("brightness").asInt()).isEqualTo(200);
      assertThat(p.path("changedAttributes").path("brightness").path("from").asInt()).isEqualTo(0);
      assertThat(p.path("changedAttributes").path("brightness").path("to").asInt()).isEqualTo(200);
      assertThat(p.path("changedAttributes").has("friendly_name")).isFalse();
      assertThat(p.path("lastUpdated").asString()).isEqualTo(at(2));
      assertThat(p.path("context").path("id").asString()).isEqualTo("ctx-" + at(2));
      assertThat(p.path("coalesced").asInt()).isZero();
      assertThat(p.path("origin").asString()).isEqualTo("LOCAL");
      // it signed in with the token, in the auth message, and subscribed to state_changed
      assertThat(ha.allWs.getFirst().received.get(0)).contains("\"type\":\"auth\"").contains(StandInHa.TOKEN);
      assertThat(ha.allWs.getFirst().received.get(1)).contains("subscribe_events").contains("state_changed");
      assertThat(h.log()).anyMatch(l -> l.contains("Listening to Home Assistant 2026.12.0 for state changes"));
      // the token is nowhere in the node's log
      assertThat(h.log()).noneMatch(l -> l.contains(StandInHa.TOKEN));
    }
  }

  @Test
  void onlyTheEntitiesNamedByIdOrPatternAreHeard() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.kitchen", "sensor.*_power", "switch.f?n"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      for (String id : List.of("light.kitchen", "light.hall", "sensor.oven_power", "sensor.oven_energy", "switch.fan", "switch.pan")) {
        ha.publish(StandInHa.stateChanged(light(id, "off", 0, at(1)), light(id, "on", 0, at(2))));
      }
      Rig.until("three messages", () -> Rig.out(h).size() == 3);
      Rig.settle();
      assertThat(ids(h)).containsExactly("light.kitchen", "sensor.oven_power", "switch.fan");
    }
  }

  @Test
  void anAttributeAloneIsNotASendUnlessAskedFor() {
    ObjectNode before = light("light.a", "on", 100, at(1));
    ObjectNode after = light("light.a", "on", 150, at(2));
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ha.publish(StandInHa.stateChanged(before, after));
      ha.publish(StandInHa.stateChanged(after, light("light.a", "off", 150, at(3))));
      Rig.until("one message", () -> Rig.out(h).size() == 1);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(1);
      assertThat(Rig.out(h).getFirst().payload().path("state").asString()).isEqualTo("off");
    }
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0, "sendWhen", "state or attributes")).start()) {
      Rig.until("the new connection", () -> ha.allWs.size() == 2 && ha.allWs.get(1).subscription >= 0);
      ha.publish(StandInHa.stateChanged(before, after));
      Rig.until("one message", () -> Rig.out(h).size() == 1);
      assertThat(Rig.out(h).getFirst().payload().path("state").asString()).isEqualTo("on");
      assertThat(Rig.out(h).getFirst().payload().path("changedAttributes").path("brightness").path("to").asInt()).isEqualTo(150);
    }
  }

  @Test
  void onlyTheNamedAttributesCount() {
    ObjectNode a1 = StandInHa.stateObject("climate.a", "heat", Map.of("temperature", 20, "battery", 90), at(1));
    ObjectNode a2 = StandInHa.stateObject("climate.a", "heat", Map.of("temperature", 20, "battery", 80), at(2));
    ObjectNode a3 = StandInHa.stateObject("climate.a", "heat", Map.of("temperature", 21, "battery", 80), at(3));
    try (NodeHarness h =
        Rig.in(ha, Map.of("entities", List.of("climate.a"), "minSeconds", 0, "sendWhen", "state or attributes", "attributes", List.of("temperature")))
            .start()) {
      Rig.listening(ha, 1);
      ha.publish(StandInHa.stateChanged(a1, a2)); // only the battery: not asked for
      ha.publish(StandInHa.stateChanged(a2, a3));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(1);
      assertThat(Rig.out(h).getFirst().payload().path("attributes").path("temperature").asInt()).isEqualTo(21);
    }
  }

  @Test
  void fromToAndAttributeFilters() {
    try (NodeHarness h =
        Rig.in(ha, Map.of("minSeconds", 0, "fromState", "off", "toState", "on", "attributesEqual", Map.of("device_class", "motion", "brightness", "5")))
            .start()) {
      Rig.listening(ha, 1);
      ObjectNode offM = StandInHa.stateObject("binary_sensor.m", "off", Map.of("device_class", "motion", "brightness", 5), at(1));
      ObjectNode onM = StandInHa.stateObject("binary_sensor.m", "on", Map.of("device_class", "motion", "brightness", 5), at(2));
      ObjectNode offD = StandInHa.stateObject("binary_sensor.d", "off", Map.of("device_class", "door", "brightness", 5), at(1));
      ObjectNode onD = StandInHa.stateObject("binary_sensor.d", "on", Map.of("device_class", "door", "brightness", 5), at(2));
      ha.publish(StandInHa.stateChanged(onM, offM)); // to off: not asked for
      ha.publish(StandInHa.stateChanged(offD, onD)); // wrong device class
      ha.publish(StandInHa.stateChanged(offM, onM));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
      Rig.settle();
      assertThat(ids(h)).containsExactly("binary_sensor.m");
    }
  }

  @Test
  void anEntityAddedOrRemovedIsSaidSo() {
    try (NodeHarness h = Rig.in(ha, Map.of("minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ObjectNode s = light("light.new", "on", 1, at(1));
      ha.publish(StandInHa.stateChanged(null, s));
      ha.publish(StandInHa.stateChanged(s, null));
      Rig.until("two messages", () -> Rig.out(h).size() == 2);
      assertThat(Rig.out(h).get(0).payload().path("added").asBoolean()).isTrue();
      assertThat(Rig.out(h).get(0).payload().path("previousState").isNull()).isTrue();
      assertThat(Rig.out(h).get(1).payload().path("removed").asBoolean()).isTrue();
      assertThat(Rig.out(h).get(1).payload().path("state").isNull()).isTrue();
    }
  }

  // ---------------------------------------------------------------- the rate limit

  @Test
  void aBusyEntityIsSentOncePerWindowWithTheLatestStateAndEachEntityOnItsOwn() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("sensor.*"), "minSeconds", 5)).start()) {
      Rig.listening(ha, 1);
      ObjectNode prev = light("sensor.a", "0", 0, at(0));
      for (int i = 1; i <= 6; i++) {
        ObjectNode next = StandInHa.stateObject("sensor.a", "" + i, Map.of(), at(i));
        ha.publish(StandInHa.stateChanged(prev, next));
        prev = next;
      }
      ha.publish(StandInHa.stateChanged(light("sensor.b", "0", 0, at(0)), StandInHa.stateObject("sensor.b", "1", Map.of(), at(1))));
      Rig.until("the first of a and the only of b", () -> Rig.out(h).size() == 2);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(2);
      assertThat(Rig.out(h).get(0).payload().path("state").asString()).isEqualTo("1");
      assertThat(Rig.out(h).get(0).payload().path("coalesced").asInt()).isZero();
      assertThat(Rig.out(h).get(1).payload().path("entityId").asString()).isEqualTo("sensor.b");
      h.advance(Duration.ofSeconds(4));
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(2); // the window is not over
      h.advance(Duration.ofSeconds(2));
      Rig.until("the held latest", () -> Rig.out(h).size() == 3);
      JsonNode last = Rig.out(h).get(2).payload();
      assertThat(last.path("entityId").asString()).isEqualTo("sensor.a");
      assertThat(last.path("state").asString()).isEqualTo("6");
      assertThat(last.path("coalesced").asInt()).isEqualTo(4); // 2..5 were merged into 6
      // quiet for the window: the next change goes at once
      h.advance(Duration.ofSeconds(10));
      ha.publish(StandInHa.stateChanged(StandInHa.stateObject("sensor.a", "6", Map.of(), at(6)), StandInHa.stateObject("sensor.a", "7", Map.of(), at(7))));
      Rig.until("at once", () -> Rig.out(h).size() == 4);
      assertThat(Rig.out(h).get(3).payload().path("coalesced").asInt()).isZero();
    }
  }

  // ---------------------------------------------------------------- events

  @Test
  void eventsOfOneTypeWithADataFilterAreNeverMerged() {
    try (NodeHarness h =
        Rig.in(ha, Map.of("listenFor", "events", "eventType", "call_service", "eventData", Map.of("domain", "light"))).start()) {
      Rig.listening(ha, 1);
      assertThat(ha.allWs.getFirst().received.get(1)).contains("\"event_type\":\"call_service\"");
      for (int i = 1; i <= 5; i++) {
        ha.publish(StandInHa.busEvent("call_service", Map.of("domain", "light", "service", "turn_on", "n", i), at(i)));
      }
      ha.publish(StandInHa.busEvent("call_service", Map.of("domain", "switch", "service", "turn_on"), at(9)));
      ha.publish(StandInHa.busEvent("other", Map.of("domain", "light"), at(10)));
      Rig.until("five events", () -> Rig.out(h).size() == 5);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(5);
      JsonNode p = Rig.out(h).getFirst().payload();
      assertThat(p.path("kind").asString()).isEqualTo("event");
      assertThat(p.path("eventType").asString()).isEqualTo("call_service");
      assertThat(p.path("data").path("service").asString()).isEqualTo("turn_on");
      assertThat(p.path("firedAt").asString()).isEqualTo(at(1));
      assertThat(p.path("context").path("id").asString()).isEqualTo("ctx-" + at(1));
      assertThat(Rig.out(h).stream().map(m -> m.payload().path("data").path("n").asInt()).toList()).containsExactly(1, 2, 3, 4, 5);
    }
  }

  // ---------------------------------------------------------------- losing the connection

  @Test
  void aDroppedConnectionIsMadeAgainAfterTheWaitAndSendsNothingTwice() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ObjectNode s1 = light("light.a", "off", 0, at(1));
      ObjectNode s2 = light("light.a", "on", 0, at(2));
      ObjectNode s3 = light("light.a", "off", 0, at(3));
      ha.publish(StandInHa.stateChanged(s1, s2));
      Rig.until("the first", () -> Rig.out(h).size() == 1);
      Rig.heard(h, ha);
      ha.dropWebSockets();
      Rig.until("the node saw the drop", () -> h.log().stream().anyMatch(l -> l.contains("Not connected to Home Assistant")));
      assertThat(h.log()).anyMatch(l -> l.contains("connecting again in 1 s"));
      assertThat(ha.subscribed()).isEmpty();
      h.advance(Duration.ofSeconds(2));
      Rig.listening(ha, 1); // signed in too
      assertThat(ha.allWs).hasSize(2);
      assertThat(ha.allWs.get(1).received.get(0)).contains("\"type\":\"auth\"");
      // Home Assistant sends the last change again (a replay): it is not sent twice
      ha.publish(StandInHa.stateChanged(s1, s2));
      ha.publish(StandInHa.stateChanged(s2, s3));
      Rig.until("the new one", () -> Rig.out(h).size() == 2);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(2);
      assertThat(Rig.out(h).get(1).payload().path("state").asString()).isEqualTo("off");
      assertThat(h.alarm()).isNull();
    }
  }

  @Test
  void theWaitGrowsAndTheAlarmComesAfterThreeFailuresAndEndsOnceItHoldsFor30Seconds() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      Rig.listening(ha, 1);
      Rig.heard(h, ha);
      ha.refuseConnections = true;
      ha.dropWebSockets();
      Rig.until("lost", () -> h.log().stream().anyMatch(l -> l.contains("connecting again in 1 s")), h::log);
      assertThat(h.alarm()).isNull(); // one failure is not yet an alarm
      h.advance(Duration.ofSeconds(1));
      Rig.until("the second", () -> h.log().stream().anyMatch(l -> l.contains("connecting again in 2 s")));
      assertThat(h.alarm()).isNull();
      h.advance(Duration.ofSeconds(2));
      Rig.until("the third", () -> h.log().stream().anyMatch(l -> l.contains("connecting again in 4 s")));
      String a = Rig.alarm(h);
      assertThat(a).startsWith("Not connected since ").contains("Trying again in 4 s (attempt 3)");
      assertThat(a).doesNotContain(StandInHa.TOKEN).doesNotContain("api/websocket");
      ha.refuseConnections = false;
      h.advance(Duration.ofSeconds(4));
      Rig.listening(ha, 1);
      // the 30 s count from when the node has its answer
      Rig.heard(h, ha);
      h.advance(Duration.ofSeconds(29));
      assertThat(h.alarm()).isNotNull(); // not yet: it must hold for 30 s
      h.advance(Duration.ofSeconds(2));
      Rig.until("the alarm ends", () -> h.alarm() == null);
    }
  }

  @Test
  void aSilentConnectionIsFoundByAPingAndMadeAgain() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      Rig.listening(ha, 1);
      Rig.heard(h, ha);
      StandInHa.Ws ws = ha.allWs.getFirst();
      ws.silent = true; // it reads and answers nothing from now on
      h.advance(Duration.ofSeconds(31)); // after 30 s of nothing: a ping
      Rig.until("a ping", () -> ws.received.stream().anyMatch(t -> t.contains("\"type\":\"ping\"")));
      h.advance(Duration.ofSeconds(16));
      Rig.until("the silence is said", () -> h.log().stream().anyMatch(l -> l.contains("went silent")));
      h.advance(Duration.ofSeconds(3));
      Rig.until("a new connection", () -> ha.subscribed().stream().anyMatch(w -> w != ws));
    }
  }

  @Test
  void aServerThatNeverAsksForTheTokenIsGivenUpOnInWords() {
    ha.silentNewConnections = true; // accepts the connection, says nothing
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      Rig.until("connected", () -> ha.allWs.size() == 1);
      Rig.settle();
      h.advance(Duration.ofSeconds(16));
      Rig.until("said", () -> h.log().stream().anyMatch(l -> l.contains("Home Assistant did not ask for the access token within 15 s")));
    }
  }

  // ---------------------------------------------------------------- sign-in refused

  @Test
  void aRefusedTokenIsSaidInWordsAtOnceAndAskedAgainSlowlyWithoutEverCrashing() {
    ha.token = "something-else";
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      String first = Rig.alarm(h);
      assertThat(first).contains("Home Assistant refused the access token").contains("Invalid access token or password").contains("put it in the Home Assistant service").contains("Trying again in 5 s");
      assertThat(first).doesNotContain(StandInHa.TOKEN);
      int[] waits = {5, 10, 20, 40, 80, 160, 300, 300};
      for (int i = 0; i < waits.length - 1; i++) {
        int connections = ha.allWs.size();
        int expected = connections + 1;
        h.advance(Duration.ofSeconds(waits[i]));
        Rig.until("another try", () -> ha.allWs.size() == expected);
        String next = "Trying again in " + waits[Math.min(expected - 1, waits.length - 1)] + " s";
        Rig.until(next, () -> h.alarm() != null && h.alarm().text().contains(next), () -> (h.alarm() == null ? "no alarm" : h.alarm().text()) + " | " + h.log());
      }
      assertThat(h.report().crashes()).isZero();
      assertThat(h.log()).anyMatch(l -> l.contains("Home Assistant did not accept the access token") && l.contains("refused 1 time in a row"));
    }
  }

  @Test
  void aNewTokenInTheServiceIsUsedOnTheNextTry() {
    ha.token = "something-else";
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      Rig.alarm(h);
      ha.token = StandInHa.TOKEN; // Home Assistant now accepts the one the service holds
      h.advance(Duration.ofSeconds(5));
      Rig.listening(ha, 1);
    }
  }

  @Test
  void aSubscriptionHomeAssistantRefusesIsSaidInWords() {
    ha.subscribeFails = true;
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"))).start()) {
      var a = h.awaitAlarm();
      assertThat(a.text()).contains("Home Assistant refused the subscription").contains("Unauthorized");
    }
  }

  @Test
  void afterAReconnectWhatChangedInTheGapIsSentOnceMarkedCatchUp() {
    ha.state("light.a", "off", Map.of());
    ha.state("light.b", "off", Map.of());
    ha.state("light.c", "off", Map.of());
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.*"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      assertThat(ha.rest("GET", "/api/states")).isEmpty(); // not at the first connection
      ObjectNode a1 = light("light.a", "on", 0, at(1));
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(0)), a1));
      Rig.until("the first", () -> Rig.out(h).size() == 1);
      Rig.heard(h, ha);
      ha.dropWebSockets();
      Rig.until("lost", () -> h.log().stream().anyMatch(l -> l.contains("connecting again in 1 s")));
      // in the gap: a flipped twice (ending off), b changed, c never changed
      synchronized (ha.states) {
        ha.states.put("light.a", StandInHa.stateObject("light.a", "off", Map.of(), at(5)));
        ha.states.put("light.b", StandInHa.stateObject("light.b", "on", Map.of(), at(6)));
        ha.states.put("light.c", StandInHa.stateObject("light.c", "off", Map.of(), "2026-12-09T09:00:00+00:00"));
      }
      h.advance(Duration.ofSeconds(2));
      Rig.listening(ha, 1);
      Rig.until("the catch-up", () -> Rig.out(h).size() >= 3);
      Rig.settle();
      var got = Rig.out(h).subList(1, Rig.out(h).size());
      assertThat(got.stream().map(m -> m.payload().path("entityId").asString()).toList()).containsExactlyInAnyOrder("light.a", "light.b", "light.c");
      assertThat(got).allMatch(m -> m.payload().path("catchUp").asBoolean());
      assertThat(got.stream().filter(m -> m.payload().path("entityId").asString().equals("light.a")).findFirst().get().payload().path("state").asString()).isEqualTo("off");
      assertThat(Rig.out(h).getFirst().payload().has("catchUp")).isFalse();
      assertThat(h.log()).anyMatch(l -> l.contains("After reconnecting, 3 states that changed during the gap were sent with catchUp: true"));
      // a second reconnect with nothing changed in the gap sends nothing
      int before = Rig.out(h).size();
      Rig.heard(h, ha);
      ha.dropWebSockets();
      Rig.until("lost again", () -> h.log().stream().filter(l -> l.contains("connecting again in")).count() >= 2);
      h.advance(Duration.ofSeconds(2));
      Rig.listening(ha, 1);
      Rig.until("read again", () -> ha.rest("GET", "/api/states").size() == 2);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(before);
    }
  }

  @Test
  void aRestartAlsoCatchesUpBecauseWhatWasSentIsSavedInNodeContext() {
    ha.state("light.a", "off", Map.of());
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(0)), light("light.a", "on", 0, at(1))));
      Rig.until("the first", () -> Rig.out(h).size() == 1);
      assertThat(ha.rest("GET", "/api/states")).isEmpty();
      // the server stops (what was sent is saved), Home Assistant changes meanwhile
      h.restart();
      assertThat(h.context(com.modcron.node.Context.Level.NODE).get(HomeAssistantIn.SENT_KEY).path("entities").has("light.a")).isTrue();
      synchronized (ha.states) {
        ha.states.put("light.a", StandInHa.stateObject("light.a", "off", Map.of(), at(9)));
      }
      Rig.until("the catch-up", () -> Rig.out(h).size() == 2);
      assertThat(Rig.out(h).get(1).payload().path("catchUp").asBoolean()).isTrue();
      assertThat(Rig.out(h).get(1).payload().path("state").asString()).isEqualTo("off");
    }
  }

  @Test
  void aChangeHeldByTheRateLimitAtAStopIsSentAfterTheRestart() {
    ha.state("sensor.e1", "1", Map.of());
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("sensor.e1"), "minSeconds", 60)).start()) {
      Rig.listening(ha, 1);
      Rig.heard(h, ha);
      ObjectNode s1 = StandInHa.stateObject("sensor.e1", "1", Map.of(), at(1));
      ObjectNode s2 = StandInHa.stateObject("sensor.e1", "2", Map.of(), at(2));
      ObjectNode s3 = StandInHa.stateObject("sensor.e1", "3", Map.of(), at(3));
      ha.publish(StandInHa.stateChanged(s1, s2)); // sent
      ha.publish(StandInHa.stateChanged(s2, s3)); // held for 60 s
      Rig.until("the first", () -> Rig.out(h).size() == 1);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(1);
      synchronized (ha.states) {
        ha.states.put("sensor.e1", s3);
      }
      h.restart(); // the held change is lost with the stop; what was saved is only what was sent
      Rig.until("the catch-up", () -> Rig.out(h).size() == 2);
      assertThat(Rig.out(h).get(1).payload().path("state").asString()).isEqualTo("3");
      assertThat(Rig.out(h).get(1).payload().path("catchUp").asBoolean()).isTrue();
    }
  }

  @Test
  void theFirstStartAfterInstallSendsNothingOld() {
    ha.state("light.a", "off", Map.of());
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      Rig.settle();
      assertThat(Rig.out(h)).isEmpty();
      assertThat(ha.rest("GET", "/api/states")).isEmpty();
    }
  }

  @Test
  void aCatchUpOfEntitiesNotNamedCoversOnlyThoseHeardBefore() {
    ha.state("light.a", "off", Map.of());
    ha.state("light.z", "off", Map.of());
    try (NodeHarness h = Rig.in(ha, Map.of("minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(0)), light("light.a", "on", 0, at(1))));
      Rig.until("the first", () -> Rig.out(h).size() == 1);
      Rig.heard(h, ha);
      ha.dropWebSockets();
      Rig.until("lost", () -> h.log().stream().anyMatch(l -> l.contains("connecting again in 1 s")));
      synchronized (ha.states) {
        ha.states.put("light.a", StandInHa.stateObject("light.a", "off", Map.of(), at(5)));
        ha.states.put("light.z", StandInHa.stateObject("light.z", "on", Map.of(), at(6)));
      }
      h.advance(Duration.ofSeconds(2));
      Rig.listening(ha, 1);
      Rig.until("the catch-up", () -> Rig.out(h).size() == 2);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(2);
      assertThat(Rig.out(h).get(1).payload().path("entityId").asString()).isEqualTo("light.a");
    }
  }

  @Test
  void disablingClosesTheConnectionAndEnablingMakesItAgain() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      h.disable();
      Rig.until("the connection is closed", () -> ha.subscribed().isEmpty());
      Rig.settle();
      assertThat(ha.allWs).hasSize(1); // and it does not come back by itself
      h.enable();
      Rig.until("a new subscription", () -> ha.allWs.size() == 2 && ha.allWs.get(1).subscription >= 0);
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(1)), light("light.a", "on", 0, at(2))));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
    }
  }

  @Test
  void aRestartSubscribesOnceAndTheOldConnectionIsGone() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      h.restart();
      Rig.until("a new subscription", () -> ha.allWs.size() == 2 && ha.allWs.get(1).subscription >= 0);
      Rig.until("the old one is closed", () -> ha.allWs.get(0).socket.isClosed());
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(1)), light("light.a", "on", 0, at(2))));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
      Rig.settle();
      assertThat(Rig.out(h)).hasSize(1);
    }
  }

  @Test
  void aFrameThatIsNotJsonIsIgnoredAndTheNodeGoesOn() {
    try (NodeHarness h = Rig.in(ha, Map.of("entities", List.of("light.a"), "minSeconds", 0)).start()) {
      Rig.listening(ha, 1);
      ha.publishRaw("this is not json");
      ha.publishRaw("{\"id\":99,\"type\":\"event\",\"event\":{\"event_type\":\"state_changed\"}}"); // another subscription's
      ha.publish(StandInHa.stateChanged(light("light.a", "off", 0, at(1)), light("light.a", "on", 0, at(2))));
      Rig.until("a message", () -> Rig.out(h).size() == 1);
      assertThat(h.log()).anyMatch(l -> l.contains("not JSON"));
    }
  }

  @Test
  void validatesTheDraftInWords() {
    var in = new HomeAssistantIn();
    var bad =
        new HomeAssistantIn.Config("ha", "state changes", List.of("Light Kitchen"), "state", null, null, null, null, 4000, null, null);
    assertThat(in.validate(bad, null)).extracting(p -> p.message()).anyMatch(m -> m.contains("is not an entity id")).anyMatch(m -> m.contains("From 0 to 3600"));
    var noType = new HomeAssistantIn.Config("ha", "events", null, null, null, null, null, null, null, " ", null);
    assertThat(in.validate(noType, null)).extracting(p -> p.message()).contains("Give the type of event to hear.");
    var oddWhen = new HomeAssistantIn.Config("ha", "state changes", List.of("light.*"), "sometimes", null, null, null, null, 1, null, null);
    assertThat(in.validate(oddWhen, null)).extracting(p -> p.message()).containsExactly("Send when is 'state' or 'state or attributes'.");
    var fine = new HomeAssistantIn.Config("ha", "state changes", List.of("light.*"), "state", null, null, null, null, 1, null, null);
    assertThat(in.validate(fine, null)).isEmpty();
  }
}

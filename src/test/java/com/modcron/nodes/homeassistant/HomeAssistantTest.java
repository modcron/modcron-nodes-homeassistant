// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class HomeAssistantTest {
  StandInHa ha;

  @BeforeEach
  void stand() throws Exception {
    ha = new StandInHa();
    ha.state("sensor.temp", "21.5", Map.of("unit_of_measurement", "°C"));
    ha.state("light.kitchen", "on", Map.of("brightness", 200));
    ha.state("light.hall", "off", Map.of());
    ha.state("switch.fan", "off", Map.of());
  }

  @AfterEach
  void close() {
    ha.close();
  }

  static JsonNode ok(NodeHarness h, String payload) {
    h.send(payload);
    h.awaitHandled(1);
    List<Message> out = h.received("out");
    assertThat(out).as("output (errors: %s)", h.received("error")).hasSize(1);
    return out.getFirst().payload();
  }

  static String refusal(NodeHarness h, String payload) {
    h.send(payload);
    h.awaitHandled(1);
    assertThat(h.received("out")).isEmpty();
    return h.received("error").getFirst().error().what();
  }

  @Test
  void callsAnActionOnEntitiesWithDataAndTheTypeOfAWholePathIsKept() throws Exception {
    try (NodeHarness h =
        Rig.node(ha, Map.of("operation", "call action", "action", "light.turn_on", "entities", List.of("{{payload.id}}", "light.hall"),
            "data", StandInHa.JSON.readTree("{\"brightness\":\"{{payload.level}}\",\"note\":\"to {{payload.id}}\"}"))).start()) {
      JsonNode r = ok(h, "{\"id\":\"light.kitchen\",\"level\":128}");
      assertThat(r.path("homeassistant").size()).isEqualTo(2);
      var call = ha.rest("POST", "/api/services/light/turn_on").getFirst();
      assertThat(call.authorization()).isEqualTo("Bearer " + StandInHa.TOKEN);
      JsonNode body = StandInHa.JSON.readTree(call.body());
      assertThat(body.path("entity_id").toString()).isEqualTo("[\"light.kitchen\",\"light.hall\"]");
      assertThat(body.path("brightness").isInt()).isTrue();
      assertThat(body.path("brightness").asInt()).isEqualTo(128);
      assertThat(body.path("note").asString()).isEqualTo("to light.kitchen");
    }
  }

  @Test
  void targetsAreAreasAndDevicesToo() throws Exception {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "light.turn_off", "areas", List.of("kitchen"), "devices", List.of("d1", "d2"))).start()) {
      ok(h, "{}");
      JsonNode body = StandInHa.JSON.readTree(ha.rest("POST", "/api/services/light/turn_off").getFirst().body());
      assertThat(body.path("area_id").toString()).isEqualTo("[\"kitchen\"]");
      assertThat(body.path("device_id").toString()).isEqualTo("[\"d1\",\"d2\"]");
      assertThat(body.has("entity_id")).isFalse();
    }
  }

  @Test
  void returnResponseAsksForTheActionsOwnAnswer() {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "weather.get_forecasts", "entities", List.of("weather.home"), "returnResponse", true)).start()) {
      JsonNode r = ok(h, "{}");
      assertThat(r.path("homeassistant").path("service_response").path("forecast").get(0).path("temperature").asInt()).isEqualTo(7);
      assertThat(ha.rest("POST", "/api/services/weather/get_forecasts").getFirst().path()).endsWith("?return_response");
    }
  }

  @Test
  void entityIdInDataAndInEntitiesIsRefusedByTheDraftCheckInWords() throws Exception {
    var config = Map.of("action", "light.turn_on", "entities", List.of("light.hall"), "data", StandInHa.JSON.readTree("{\"entity_id\":\"light.kitchen\"}"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> Rig.node(ha, config).start())
        .hasMessageContaining("Data has entity_id and so does Entities: give it in one of them.");
  }

  @Test
  void anActionThatIsNotOneIsRefusedBeforeAnythingIsSent() {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "{{payload.a}}")).start()) {
      assertThat(refusal(h, "{\"a\":\"light\"}")).contains("The action must be a domain, a dot and a name in lower case, such as light.turn_on, not 'light'");
      assertThat(ha.seen).isEmpty();
    }
  }

  @Test
  void anUnknownActionIsHomeAssistantsAnswerInWords() {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "nowhere.go")).start()) {
      assertThat(refusal(h, "{}")).startsWith("Home Assistant answered 404: Service not found.");
    }
  }

  @Test
  void readsOneStateAndSaysInWordsWhenThereIsNone() {
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "{{payload.entityId}}")).start()) {
      JsonNode r = ok(h, "{\"entityId\":\"sensor.temp\"}");
      assertThat(r.path("homeassistant").path("state").asString()).isEqualTo("21.5");
      assertThat(r.path("homeassistant").path("attributes").path("unit_of_measurement").asString()).isEqualTo("°C");
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "{{payload.entityId}}")).start()) {
      assertThat(refusal(h, "{\"entityId\":\"sensor.nope\"}")).startsWith("Home Assistant has no entity 'sensor.nope'");
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "{{payload.entityId}}")).start()) {
      assertThat(refusal(h, "{\"entityId\":\"Not An Id\"}")).contains("'not an id' is not an entity id");
    }
  }

  @Test
  void readsManyStatesAllOrByPatternAndDomain() {
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get states")).start()) {
      assertThat(ok(h, "{}").path("homeassistant").size()).isEqualTo(4);
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get states", "filterEntities", List.of("light.*", "sensor.temp"))).start()) {
      assertThat(ok(h, "{}").path("homeassistant").size()).isEqualTo(3);
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get states", "domains", List.of("switch", "sensor"))).start()) {
      var r = ok(h, "{}").path("homeassistant");
      assertThat(r.size()).isEqualTo(2);
      assertThat(r.get(0).path("entity_id").asString()).isEqualTo("sensor.temp");
    }
  }

  @Test
  void firesAnEventWithData() throws Exception {
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "fire event", "eventType", "my_event", "data", StandInHa.JSON.readTree("{\"who\":\"{{payload.who}}\"}"))).start()) {
      JsonNode r = ok(h, "{\"who\":\"ada\"}");
      assertThat(r.path("homeassistant").path("message").asString()).isEqualTo("Event my_event fired.");
      assertThat(ha.rest("POST", "/api/events/my_event").getFirst().body()).isEqualTo("{\"who\":\"ada\"}");
    }
  }

  @Test
  void rendersATemplateThatModcronLeavesAlone() throws Exception {
    String t = "{{ states('sensor.temp') | float }} and {{ x }}";
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "render template", "template", t, "variables", StandInHa.JSON.readTree("{\"x\":\"{{payload.x}}\"}"))).start()) {
      JsonNode r = ok(h, "{\"x\":7}");
      assertThat(r.path("homeassistant").asString()).isEqualTo("rendered: " + t + " with {\"x\":7}");
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "render template", "template", "{{ [1,2,3] | tojson }}", "asJson", true)).start()) {
      assertThat(ok(h, "{}").path("homeassistant").toString()).isEqualTo("[1,2,3]");
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "render template", "template", "{{ boom }}")).start()) {
      assertThat(refusal(h, "{}")).startsWith("Home Assistant answered 400: TemplateSyntaxError");
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "render template", "template", "plain text", "asJson", true)).start()) {
      assertThat(refusal(h, "{}")).startsWith("The template rendered text that is not JSON");
    }
  }

  @Test
  void aRefusedTokenIsSaidInWordsAndTheTokenIsNowhereInIt() {
    ha.token = "something-else";
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "light.hall")).start()) {
      String w = refusal(h, "{}");
      assertThat(w).contains("Home Assistant did not accept the access token (401)").contains("put it in the Home Assistant service");
      assertThat(w).doesNotContain(StandInHa.TOKEN);
    }
  }

  @Test
  void aCallThatChangesSomethingIsNeverSentAgainAfterTheConnectionIsLost() {
    ha.dropRestAfterReading = true;
    try (NodeHarness h = Rig.node(ha, Map.of("action", "switch.toggle", "entities", List.of("switch.fan"))).start()) {
      String w = refusal(h, "{}");
      assertThat(w).contains("may or may not have been carried out");
      assertThat(ha.rest("POST", "/api/services/switch/toggle")).hasSize(1);
    }
  }

  @Test
  void aCallWhoseAnswerCannotBeReadSaysItMayHaveBeenCarriedOut() {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "garbled.go")).start()) {
      String w = refusal(h, "{}");
      // the kit's words for a request that was sent and whose answer cannot be read
      assertThat(w).contains("The request to Home Assistant was sent and may have been carried out; its answer could not be read").contains("check before sending it again");
      assertThat(ha.rest("POST", "/api/services/garbled/go")).hasSize(1);
    }
  }

  @Test
  void aReadIsTriedAgainAfterALostConnection() {
    ha.dropRestAfterReading = true;
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "light.hall")).start()) {
      h.send("{}");
      Rig.until("the node gave up", () -> {
        h.advance(java.time.Duration.ofSeconds(30)); // its waits between tries are on the harness's clock
        return h.report().handled() >= 1;
      });
      h.awaitHandled(1);
      assertThat(h.received("error").getFirst().error().what()).contains("Home Assistant");
      assertThat(ha.rest("GET", "/api/states/light.hall").size()).isGreaterThan(1);
    }
  }

  @Test
  void simulatedItSendsNothingThatChangesAndShowsWhatItWouldSend() throws Exception {
    try (NodeHarness h = Rig.node(ha, Map.of("action", "light.turn_on", "entities", List.of("light.hall"), "data", StandInHa.JSON.readTree("{\"brightness\":5}"))).simulating(true).start()) {
      JsonNode r = ok(h, "{}").path("homeassistant");
      assertThat(r.path("simulated").asBoolean()).isTrue();
      assertThat(r.path("wouldSend").path("method").asString()).isEqualTo("POST");
      assertThat(r.path("wouldSend").path("path").asString()).isEqualTo("/api/services/light/turn_on");
      assertThat(r.path("wouldSend").path("body").path("brightness").asInt()).isEqualTo(5);
      assertThat(r.toString()).doesNotContain(StandInHa.TOKEN);
      assertThat(ha.seen).isEmpty();
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "fire event", "eventType", "e")).simulating(true).start()) {
      assertThat(ok(h, "{}").path("homeassistant").path("simulated").asBoolean()).isTrue();
      assertThat(ha.seen).isEmpty();
    }
    try (NodeHarness h = Rig.node(ha, Map.of("operation", "get state", "entity", "light.hall")).simulating(true).start()) {
      assertThat(ok(h, "{}").path("homeassistant").path("state").asString()).isEqualTo("off"); // a read changes nothing
    }
  }

  @Test
  void theServiceIsNamedInWordsWhenItIsWrong() {
    try (NodeHarness h = NodeHarness.of(HomeAssistant.class).config(Map.of("instance", "ha", "operation", "get state", "entity", "light.hall"))
        .service("ha", new HomeAssistantInstance("ftp://x", "t", false)).start()) {
      assertThat(refusal(h, "{}")).isEqualTo("The address of the Home Assistant service 'ha' must start with http:// or https://");
    }
    try (NodeHarness h = NodeHarness.of(HomeAssistant.class).config(Map.of("instance", "ha", "operation", "get state", "entity", "light.hall"))
        .service("ha", new HomeAssistantInstance(ha.url(), " ", false)).start()) {
      assertThat(refusal(h, "{}")).isEqualTo("Home Assistant is not set up yet: the service 'ha' needs its access token.");
    }
  }

  @Test
  void validatesTheDraftInWords() {
    var node = new HomeAssistant();
    var base = new HomeAssistant.Config("ha", "call action", "Light", List.of("not an id"), null, null, null, null, null, null, null, null, null, null, null, "payload.x");
    assertThat(node.validate(base, null)).extracting(p -> p.message())
        .anyMatch(m -> m.startsWith("An action is a domain, a dot and a name"))
        .anyMatch(m -> m.contains("'not an id' is not an entity id"));
    var badPath = new HomeAssistant.Config("ha", "get state", null, null, null, null, null, null, "light.a", null, null, null, null, null, null, "tags");
    assertThat(node.validate(badPath, null)).extracting(p -> p.message()).contains("The result can only be written under payload.");
    var badPattern = new HomeAssistant.Config("ha", "get states", null, null, null, null, null, null, null, List.of("Light *"), null, null, null, null, null, null);
    assertThat(node.validate(badPattern, null)).extracting(p -> p.message()).anyMatch(m -> m.contains("is not an entity id (such as light.kitchen) or a pattern"));
  }
}

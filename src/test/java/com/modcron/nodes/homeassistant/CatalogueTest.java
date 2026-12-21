// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.ServiceView;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types. */
class CatalogueTest {

  /** Home Assistant calls what a node runs an action (it used to say service): never "call service". */
  static final Pattern OLD_WORD = Pattern.compile("(?i)call(s|ing)? (a |an |the )?service|action service|\\bservice call");

  static List<NodeTypeInfo> load() {
    Engine engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(HomeAssistantIn.class, HomeAssistant.class, HomeAssistantInstance.class)
            .build();
    engine.start();
    try {
      return engine.monitor().nodeTypes();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
  }

  @Test
  void everyTypeIsDescribedAndEveryFieldHasHelp() {
    List<NodeTypeInfo> types = load();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("home-assistant-in", "home-assistant");
    for (NodeTypeInfo t : types) {
      assertThat(t.category()).as(t.id()).isEqualTo("home-assistant");
      assertThat(t.icon()).as(t.id()).isEqualTo("home");
      assertThat(t.description()).as(t.id()).contains("Not yet tried against a real Home Assistant");
      var instance = t.fields().stream().filter(f -> f.name().equals("instance")).findFirst().orElseThrow();
      assertThat(instance.kind()).isEqualTo("service");
      assertThat(instance.serviceType()).isEqualTo("home-assistant");
      assertThat(instance.required()).isTrue();
      for (var f : t.fields()) {
        assertThat(f.label()).as(t.id() + "." + f.name()).isNotBlank();
        assertThat(f.help()).as(t.id() + "." + f.name()).isNotBlank();
        if (f.templates()) {
          assertThat(f.help()).as(t.id() + "." + f.name() + " says {{path}}").contains("{{path}}");
        }
        assertThat(OLD_WORD.matcher(f.label() + " " + f.help()).find()).as(t.id() + "." + f.name()).isFalse();
      }
      assertThat(OLD_WORD.matcher(t.description()).find()).as(t.id()).isFalse();
    }
  }

  @Test
  void theDomainsHelpQuotesNoAnswerCapAndNoSmallServerFigure() {
    NodeTypeInfo n = load().stream().filter(t -> t.id().equals("home-assistant")).findFirst().orElseThrow();
    var domains = n.fields().stream().filter(f -> f.name().equals("domains")).findFirst().orElseThrow();
    assertThat(domains.help())
        .contains("depends on the server's memory and on what else it holds")
        .contains("the node gives an error in words")
        .doesNotContain("10 MB")
        .doesNotContain("128 MB")
        .doesNotContain("up to");
  }

  @Test
  void theTemplateFieldIsNotAModcronTemplate() {
    NodeTypeInfo n = load().stream().filter(t -> t.id().equals("home-assistant")).findFirst().orElseThrow();
    var template = n.fields().stream().filter(f -> f.name().equals("template")).findFirst().orElseThrow();
    assertThat(template.templates()).isFalse();
    assertThat(template.help()).contains("not a Modcron path");
  }

  @Test
  void homeAssistantInTakesOutsideInput() {
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("home-assistant-in")).findFirst().orElseThrow();
    assertThat(in.kind()).isEqualTo("trigger");
    assertThat(in.fields().stream().filter(f -> f.name().equals("minSeconds")).findFirst().orElseThrow().defaultValue().toString()).isEqualTo("1");
  }

  @Test
  void theServiceHoldsTheTokenAsASecret() {
    Engine engine = Engine.builder().classPathNodeTypes(false).nodeTypes(HomeAssistantInstance.class).build();
    engine.start();
    try {
      var s = engine.monitor().serviceTypes().stream().filter(x -> x.id().equals("home-assistant")).findFirst().orElseThrow();
      assertThat(s.fields()).extracting("name").containsExactly("url", "token", "skipTlsChecks");
      assertThat(s.fields().get(1).kind()).isEqualTo("secret");
      assertThat(s.fields().get(1).required()).isTrue();
    } finally {
      engine.shutdown(java.time.Duration.ZERO);
    }
    assertThat(new HomeAssistantInstance("http://ha.local:8123/", StandInHa.TOKEN, false).toString())
        .doesNotContain(StandInHa.TOKEN)
        .contains("http://ha.local:8123");
  }

  @Test
  void theAddressIsCheckedInWordsAndTheWebSocketAddressIsMadeFromIt() {
    assertThat(new HomeAssistantInstance("http://ha.local:8123/", "t", false).webSocketAddress().toString()).isEqualTo("ws://ha.local:8123/api/websocket");
    assertThat(new HomeAssistantInstance("https://example.com/ha", "t", false).webSocketAddress().toString()).isEqualTo("wss://example.com/ha/api/websocket");
    assertThat(new HomeAssistantInstance("", "t", false).addressProblem()).contains("is empty");
    assertThat(new HomeAssistantInstance("ha.local", "t", false).addressProblem()).contains("must start with http:// or https://");
    assertThat(new HomeAssistantInstance("http://u:p@ha.local", "t", false).addressProblem()).contains("no place for a user");
    assertThat(new HomeAssistantInstance("http://ha.local?x=1", "t", false).addressProblem()).contains("no place for a user");
    assertThat(new HomeAssistantInstance("http://ha.local:8123", "t", false).addressProblem()).isNull();
  }

  @Test
  void theDeployCountsTheWebSocketAndSaysWhenTheCertificateIsNotChecked() {
    var in = new HomeAssistantIn();
    var c = new HomeAssistantIn.Config("ha", null, null, null, null, null, null, null, null, null, null);
    ServiceView plain = svc(new HomeAssistantInstance("http://ha.local:8123", "t", false));
    ServiceView tls = svc(new HomeAssistantInstance("https://ha.local", "t", false));
    ServiceView skipping = svc(new HomeAssistantInstance("https://ha.local", "t", true));
    ServiceView skippingButHttp = svc(new HomeAssistantInstance("http://ha.local", "t", true));
    assertThat(in.connections(c, plain)).containsExactly(ConnectionNeed.outboundWebSocket(false));
    assertThat(in.connections(c, tls)).containsExactly(ConnectionNeed.outboundWebSocket(true));
    assertThat(in.connections(c, ServiceView.NONE)).isEmpty();
    assertThat(in.skipsTlsChecks(c, plain)).isFalse();
    assertThat(in.skipsTlsChecks(c, tls)).isFalse();
    assertThat(in.skipsTlsChecks(c, skipping)).isTrue();
    assertThat(in.skipsTlsChecks(c, skippingButHttp)).isFalse();
    var node = new HomeAssistant();
    var nc = new HomeAssistant.Config("ha", null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    assertThat(node.skipsTlsChecks(nc, skipping)).isTrue();
    assertThat(node.skipsTlsChecks(nc, tls)).isFalse();
  }

  private static ServiceView svc(HomeAssistantInstance i) {
    return new ServiceView() {
      @SuppressWarnings("unchecked")
      @Override
      public <S extends Record> S service(String name, Class<S> type) {
        return type == HomeAssistantInstance.class ? (S) i : null;
      }
    };
  }

  @Test
  void helpAndDescriptionsMakeNoPromiseTheNodeDoesNotKeep() {
    for (NodeTypeInfo t : load()) {
      assertThat(t.description()).as(t.id()).doesNotContain("exactly once").doesNotContain("never loses");
    }
    NodeTypeInfo in = load().stream().filter(t -> t.id().equals("home-assistant-in")).findFirst().orElseThrow();
    assertThat(in.description()).contains("does not replay what happened while the connection was down");
    assertThat(Map.of()).isEmpty();
  }

  @Test
  void sizesAreSaidInMbAndKbNeverMibOrKib() {
    for (NodeTypeInfo t : load()) {
      org.assertj.core.api.Assertions.assertThat(String.valueOf(t.description()))
          .as(t.id())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(t.id(), t.fields());
    }
  }

  private static void unitsOf(String where, java.util.List<com.modcron.engine.FieldInfo> fields) {
    if (fields == null) {
      return;
    }
    for (var f : fields) {
      org.assertj.core.api.Assertions.assertThat(f.label() + " / " + f.help())
          .as(where + "." + f.name())
          .doesNotContainPattern("[KMG]iB");
      unitsOf(where + "." + f.name(), f.fields());
    }
  }
}

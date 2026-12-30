// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Why;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.TlsTrust;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Home Assistant's REST API for one call of a node, through the kit's {@link KitHttp}, so the house
 * rules hold: a call that changes something (a POST) is never sent again once it may have reached
 * Home Assistant, answers are read under the node's working memory, errors are in words, and the
 * token is blanked in every text. Made from the service's settings as they are at the call, so a
 * token changed in the server's encrypted secrets file is used at once.
 */
final class Api implements AutoCloseable {
  /** The service's name in errors and log lines. */
  static final String SERVICE = "Home Assistant";

  static final JsonMapper JSON = JsonMapper.builder().build();

  /**
   * Measured on a 512 MB server: a single answer up to 75 MB was delivered 3 of 3; 60 MB leaves room
   * for other work. The parser's working copy of a long text is not counted, so a larger answer could
   * end the server.
   */
  static final long ANSWER_STOP_BYTES = 60L * 1024 * 1024;

  private final KitHttp http;
  private final String token;

  private Api(KitHttp http, String token) {
    this.http = http;
    this.token = token;
  }

  /**
   * The service a node names, with its secret filled in.
   *
   * @throws NodeError in words if there is none, or it has no usable address or token
   */
  static HomeAssistantInstance instance(NodeHost<?> host, String name) throws NodeError {
    if (Support.blank(name)) {
      throw new NodeError("Choose a Home Assistant service");
    }
    HomeAssistantInstance i = host.service(name, HomeAssistantInstance.class);
    if (i == null) {
      throw new NodeError("There is no Home Assistant service named '" + name + "'");
    }
    String bad = i.addressProblem();
    if (bad != null) {
      throw new NodeError(bad.replace("the Home Assistant service", "the Home Assistant service '" + name + "'"));
    }
    if (Support.blank(i.token())) {
      throw new com.modcron.kit.NotSetUp(
          "Home Assistant is not set up yet: the service '" + name + "' needs its access token.");
    }
    return i;
  }

  /** A client of the service for one message. Close it. */
  static Api of(NodeHost<?> host, String name, int tries) throws NodeError {
    HomeAssistantInstance i = instance(host, name);
    String token = i.token().strip();
    KitHttp.Builder b;
    try {
      b = i.unverified() ? KitHttp.of(host, i.base(), TlsTrust.UNVERIFIED) : KitHttp.of(host, i.base());
    } catch (IllegalArgumentException e) {
      throw new NodeError("The address of the Home Assistant service '" + name + "': " + Why.of(e));
    }
    b.service(SERVICE).secret(token).maxTries(tries).errorWords(Api::words).answerCap(ANSWER_STOP_BYTES);
    return new Api(b.build(), token);
  }

  boolean simulating() {
    return http.simulating();
  }

  String scrub(String text) {
    return http.scrub(text);
  }

  JsonNode get(String path) throws NodeError {
    return get(path, false);
  }

  /**
   * A read; {@code holding}: the caller holds working memory of its own, so reading the answer never
   * waits for more (refused at once as {@code Overloaded}).
   */
  JsonNode get(String path, boolean holding) throws NodeError {
    KitRequest r = KitRequest.get(path).bearer(token);
    if (holding) {
      r.holding();
    }
    try (KitAnswer a = http.send(r)) {
      return a.json();
    }
  }

  JsonNode post(String path, JsonNode body) throws NodeError {
    KitRequest r = KitRequest.post(path).bearer(token);
    if (body != null) {
      r.json(body);
    }
    try (KitAnswer a = http.send(r)) {
      return a.json();
    } catch (CallFailed e) {
      throw unreadable(e);
    }
  }

  /**
   * The request was sent, so a call that changes something may have been carried out even when
   * its answer cannot be read (too large, not JSON): say so, and to check before sending it again.
   */
  private NodeError unreadable(CallFailed e) {
    if ((e.kind() == CallFailed.Kind.TOO_LARGE || e.kind() == CallFailed.Kind.NOT_JSON)
        && !e.mayHaveBeenCarriedOut()) {
      return new NodeError(
          e.getMessage()
              + ". The request was sent, so it may have been carried out: check Home Assistant"
              + " before sending it again",
          e);
    }
    return e;
  }

  /** A POST whose answer is text (a rendered template). */
  String postForText(String path, JsonNode body) throws NodeError {
    try (KitAnswer a = http.send(KitRequest.post(path).bearer(token).json(body))) {
      return a.text();
    } catch (CallFailed e) {
      throw unreadable(e);
    }
  }

  /** The answer's words: Home Assistant's {@code message} when it gives one, else the text. */
  static String words(int status, String answer) {
    String d = description(answer);
    return switch (status) {
      case 401 ->
          "Home Assistant did not accept the access token (401). Make a new long-lived access"
              + " token in Home Assistant (your profile, Security) and put it in the Home"
              + " Assistant service";
      case 403 ->
          "Home Assistant refused this (403)" + (d == null ? "" : ": " + d)
              + ". The user the access token belongs to may not do it";
      case 404 ->
          "Home Assistant answered 404: " + (d == null ? "not found" : d)
              + " (the entity, action or event is not there, or this address is not Home"
              + " Assistant's REST API)";
      default -> d == null ? null : "Home Assistant answered " + status + ": " + d;
    };
  }

  /** Home Assistant's {@code message} in an error answer, or its plain text, cut; null if none. */
  static String description(String answer) {
    if (answer == null || answer.isBlank()) {
      return null;
    }
    String s = answer.strip();
    if (s.startsWith("{")) {
      try {
        String m = JSON.readTree(s).path("message").asString("").strip();
        return m.isEmpty() ? null : Support.cut(m, 300);
      } catch (RuntimeException notJson) {
        return null;
      }
    }
    return s.startsWith("<") ? null : Support.cut(s, 300);
  }

  static final Pattern PATH_WORD = Pattern.compile("[A-Za-z0-9_.:-]+");

  @Override
  public void close() {
    http.close();
  }
}

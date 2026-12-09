// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.kit.Why;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/** Small helpers the Home Assistant nodes share. */
final class Support {
  private Support() {}

  static final JsonNodeFactory F = JsonNodeFactory.instance;

  /** An entity id: a domain, a dot and an object id, as Home Assistant writes them. */
  static final Pattern ENTITY_ID = Pattern.compile("[a-z0-9_]+\\.[a-z0-9_]+");

  /** A domain or an action's name. */
  static final Pattern WORD = Pattern.compile("[a-z0-9_]+");

  /** An event type: no spaces, no slash. */
  static final Pattern EVENT_TYPE = Pattern.compile("[A-Za-z0-9_.:-]{1,100}");

  private static final Pattern WHOLE = Pattern.compile("\\s*\\{\\{([^{}]+)}}\\s*");

  static boolean blank(String s) {
    return s == null || s.isBlank();
  }

  /** Renders {{path}} in a field and trims it; null and blank give "". */
  static String text(String template, Message in) throws NodeError {
    if (blank(template)) {
      return "";
    }
    try {
      return Path.render(template, in).strip();
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + Why.of(e), e);
    }
  }

  /** Renders a field that must not be empty; {@code what} names it in the error. */
  static String required(String template, Message in, String what) throws NodeError {
    String t = text(template, in);
    if (t.isEmpty()) {
      throw new NodeError(
          "There is no " + what + (blank(template) ? "" : " (" + template.strip() + " is empty)"));
    }
    return t;
  }

  /**
   * A JSON value with every {{path}} in its texts filled in, at any depth. A text that is nothing
   * but one {{path}} becomes the value there, whatever its type (a number stays a number); other
   * texts are rendered as text.
   */
  static JsonNode renderJson(JsonNode value, Message in) throws NodeError {
    if (value == null || value.isNull()) {
      return value;
    }
    try {
      return render(value, in);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Bad path in a field: " + Why.of(e), e);
    }
  }

  private static JsonNode render(JsonNode v, Message in) {
    if (v.isString()) {
      String s = v.asString();
      if (s.indexOf('{') < 0) {
        return v;
      }
      Matcher m = WHOLE.matcher(s);
      if (m.matches() && !s.contains("{{{")) {
        String p = m.group(1).strip();
        if (Path.isValid(p)) {
          JsonNode got = Path.parse(p).read(in);
          return got == null ? F.nullNode() : got;
        }
      }
      return F.stringNode(Path.render(s, in));
    }
    if (v.isObject()) {
      var o = F.objectNode();
      v.properties().forEach(e -> o.set(e.getKey(), render(e.getValue(), in)));
      return o;
    }
    if (v.isArray()) {
      var a = F.arrayNode();
      v.forEach(e -> a.add(render(e, in)));
      return a;
    }
    return v;
  }

  /** The non-blank entries of a list field, each rendered and trimmed. */
  static List<String> list(List<String> entries, Message in) throws NodeError {
    List<String> out = new ArrayList<>();
    if (entries != null) {
      for (String e : entries) {
        String t = text(e, in);
        if (!t.isEmpty()) {
          out.add(t);
        }
      }
    }
    return out;
  }

  /** Writes a result at the result path ({@code payload.homeassistant} when none is set). */
  static Message write(Message in, String resultPath, JsonNode result) throws NodeError {
    try {
      return Path.parse(blank(resultPath) ? "payload.homeassistant" : resultPath.strip())
          .write(in, result);
    } catch (IllegalArgumentException e) {
      throw new NodeError("Cannot write the result: " + Why.of(e), e);
    }
  }

  /** Checks a result path field: a valid path under payload. */
  static void checkResultPath(String resultPath, List<Problem> problems) {
    if (blank(resultPath)) {
      return;
    }
    if (!Path.isValid(resultPath.strip())) {
      problems.add(Problem.error("resultPath", "Not a valid path."));
    } else if (!Path.parse(resultPath.strip()).root().equals("payload")) {
      problems.add(Problem.error("resultPath", "The result can only be written under payload."));
    }
  }

  /** Checks the {{path}}s in a field. */
  static void checkTemplate(String field, String value, List<Problem> problems) {
    if (blank(value)) {
      return;
    }
    try {
      for (String p : Path.templatePaths(value)) {
        if (!Path.isValid(p)) {
          problems.add(Problem.error(field, "Not a valid path: {{" + p + "}}"));
        }
      }
    } catch (IllegalArgumentException e) {
      problems.add(Problem.error(field, Why.of(e)));
    }
  }

  /** Checks the {{path}}s in the texts of a JSON value. */
  static void checkTemplates(String field, JsonNode value, List<Problem> problems) {
    if (value == null) {
      return;
    }
    if (value.isString()) {
      checkTemplate(field, value.asString(), problems);
    } else if (value.isObject() || value.isArray()) {
      value.forEach(e -> checkTemplates(field, e, problems));
    }
  }

  /** A text cut to at most {@code chars} characters, for quoting a value in an error. */
  static String cut(String text, int chars) {
    if (text == null) {
      return "";
    }
    if (text.length() <= chars) {
      return text;
    }
    int end = chars;
    if (Character.isHighSurrogate(text.charAt(end - 1))) {
      end--;
    }
    return text.substring(0, end) + "…";
  }

  /** "1 state change", "2 state changes". */
  static String count(long n, String one) {
    return n + " " + one + (n == 1 ? "" : "s");
  }

  private static final Pattern ADDRESS = Pattern.compile("(?i)\\b(wss?|https?)://[^\\s\"')]+");

  /**
   * A text with every ws:// or wss:// address cut to its scheme, host and port: an address may
   * carry a path of a proxy, and alarm and log text are shown.
   */
  static String withoutAddresses(String text) {
    if (text == null) {
      return "";
    }
    Matcher m = ADDRESS.matcher(text);
    StringBuilder b = new StringBuilder();
    while (m.find()) {
      String shown;
      try {
        java.net.URI u = java.net.URI.create(m.group());
        shown =
            m.group(1).toLowerCase(Locale.ROOT)
                + "://"
                + (u.getHost() == null ? "?" : u.getHost())
                + (u.getPort() < 0 ? "" : ":" + u.getPort());
      } catch (RuntimeException e) {
        shown = m.group(1).toLowerCase(Locale.ROOT) + "://\u2026";
      }
      m.appendReplacement(b, Matcher.quoteReplacement(shown));
    }
    m.appendTail(b);
    return b.toString();
  }
}

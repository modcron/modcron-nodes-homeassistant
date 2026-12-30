// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.kit.CallFailed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Home Assistant: call an action (what Home Assistant used to call a service), read one entity's
 * state or many, fire an event and render a template, through Home Assistant's REST API.
 */
@NodeType(
    id = "home-assistant",
    name = "Home Assistant",
    category = "home-assistant",
    icon = "home",
    simulateSafe = true,
    description =
        "Acts on a Home Assistant server through its REST API. call action: run an action"
            + " (light.turn_on, climate.set_temperature, script.my_script, notify.mobile_app_x ...)"
            + " on entities, areas or devices, with data; the result is the states that changed,"
            + " and with Return response the action's own answer. get state: one entity's state"
            + " and attributes. get states: every entity's, or those named by ids, patterns"
            + " (light.*) or domains. fire event: send an event on Home Assistant's event bus."
            + " render template: have Home Assistant render a Jinja template (its {{ states(...) }}"
            + " is Home Assistant's own, not a Modcron path). A call that changes something is"
            + " never sent again once it may have reached Home Assistant: after a lost connection"
            + " or a timeout, the error says so and the flow decides. A refused access token, an"
            + " unknown entity and Home Assistant's own refusals come out of the error output in"
            + " words. When simulated, call action and fire event send nothing: the result shows"
            + " what would be sent; the reads (get state, get states, render template) do run, as"
            + " they change nothing."
            + Help.NOT_TRIED)
public class HomeAssistant implements ProcessNode<HomeAssistant.Config> {

  static final String CALL_ACTION = "call action";
  static final String GET_STATE = "get state";
  static final String GET_STATES = "get states";
  static final String FIRE_EVENT = "fire event";
  static final String RENDER_TEMPLATE = "render template";

  static final List<String> OPERATIONS =
      List.of(CALL_ACTION, GET_STATE, GET_STATES, FIRE_EVENT, RENDER_TEMPLATE);

  /** Where the result goes when no result path is set. */
  static final String RESULT_PATH = "payload.homeassistant";

  public record Config(
      @Field(
              label = "Home Assistant",
              kind = FieldKind.SERVICE,
              serviceType = "home-assistant",
              required = true,
              help = Help.INSTANCE)
          String instance,
      @Field(
              label = "Operation",
              kind = FieldKind.SELECT,
              required = true,
              options = {CALL_ACTION, GET_STATE, GET_STATES, FIRE_EVENT, RENDER_TEMPLATE},
              defaultValue = "\"" + CALL_ACTION + "\"",
              help =
                  "What to do. call action: run an action such as light.turn_on. get state: one"
                      + " entity's state. get states: many entities' states. fire event: put an"
                      + " event on Home Assistant's event bus. render template: have Home"
                      + " Assistant render a template.")
          String operation,
      @Field(
              label = "Action",
              templates = true,
              showWhen = "operation=" + CALL_ACTION,
              help =
                  "The action to run, its domain, a dot and its name: light.turn_on,"
                      + " switch.toggle, script.turn_on, notify.notify. May hold {{path}}.")
          String action,
      @Field(
              label = "Entities",
              kind = FieldKind.LIST,
              templates = true,
              showWhen = "operation=" + CALL_ACTION,
              help =
                  "The entities the action is for, by id (light.kitchen); each may hold {{path}},"
                      + " such as {{payload.entityId}}. Leave empty for an action that names"
                      + " none, or put entity_id in Data instead (not both).")
          List<String> entities,
      @Field(
              label = "Areas",
              kind = FieldKind.LIST,
              templates = true,
              showWhen = "operation=" + CALL_ACTION,
              help =
                  "Optional. Area ids: the action is for every entity in them (as target area_id)."
                      + " Each may hold {{path}}.")
          List<String> areas,
      @Field(
              label = "Devices",
              kind = FieldKind.LIST,
              templates = true,
              showWhen = "operation=" + CALL_ACTION,
              help =
                  "Optional. Device ids: the action is for every entity of them (as target"
                      + " device_id). Each may hold {{path}}.")
          List<String> devices,
      @Field(
              label = "Data",
              kind = FieldKind.JSON,
              templates = true,
              showWhen = "operation=" + CALL_ACTION + "|" + FIRE_EVENT,
              help =
                  "Optional. A JSON object: the action's data (for light.turn_on, {\"brightness\":"
                      + " 128}) or the event's data. A text that is only {{path}} becomes the value"
                      + " there with its own type (a number stays a number); in other texts {{path}}"
                      + " is filled in as text.")
          JsonNode data,
      @Field(
              label = "Return response",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + CALL_ACTION,
              help =
                  "On: ask for the action's own answer, for actions that give one (weather.get"
                      + " _forecasts, calendar.get_events). The result is then {changed_states,"
                      + " service_response}. Home Assistant refuses it for an action that gives"
                      + " none, and says so.")
          Boolean returnResponse,
      @Field(
              label = "Entity",
              templates = true,
              defaultValue = "\"{{payload.entityId}}\"",
              showWhen = "operation=" + GET_STATE,
              help =
                  "The entity's id, such as sensor.living_room_temperature. May hold {{path}}; the"
                      + " default reads the id Home Assistant In sent. An entity Home Assistant"
                      + " does not know is an error in words.")
          String entity,
      @Field(
              label = "Entities (ids or patterns)",
              kind = FieldKind.LIST,
              templates = true,
              showWhen = "operation=" + GET_STATES,
              help =
                  "Optional. Only these entities: ids (light.kitchen) or patterns (light.*,"
                      + " sensor.*_power; * is any run of characters); each may hold {{path}}. Empty: every entity.")
          List<String> filterEntities,
      @Field(
              label = "Domains",
              kind = FieldKind.LIST,
              showWhen = "operation=" + GET_STATES,
              help =
                  "Optional. Only these domains (light, sensor, switch ...). Home Assistant sends"
                      + " every entity's state in one answer. Whether the node can read it depends on the"
                      + " server's memory and on what else it holds. When the server has no room for that"
                      + " answer now, the node gives an error in words: name fewer domains, or try again"
                      + " later.")
          List<String> domains,
      @Field(
              label = "Event type",
              templates = true,
              showWhen = "operation=" + FIRE_EVENT,
              help =
                  "The event's type, such as my_event: letters, digits, _ . : and -. May hold"
                      + " {{path}}.")
          String eventType,
      @Field(
              label = "Template",
              kind = FieldKind.MULTILINE,
              showWhen = "operation=" + RENDER_TEMPLATE,
              help =
                  "A Home Assistant template (Jinja), such as {{ states('sensor.temp') | float"
                      + " }}. Sent to Home Assistant as it is: it is not a Modcron path, so"
                      + " Modcron fills nothing in (give values through Variables).")
          String template,
      @Field(
              label = "Variables",
              kind = FieldKind.JSON,
              templates = true,
              showWhen = "operation=" + RENDER_TEMPLATE,
              help =
                  "Optional. A JSON object of variables the template can use by name. A text that"
                      + " is only {{path}} becomes the value there with its own type; in other"
                      + " texts {{path}} is filled in as text.")
          JsonNode variables,
      @Field(
              label = "Result as JSON",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              showWhen = "operation=" + RENDER_TEMPLATE,
              help =
                  "Off: the result is the rendered text. On: it is read as JSON (for a template"
                      + " that renders a list or an object, with | tojson); text that is not JSON"
                      + " is an error.")
          Boolean asJson,
      @Field(
              label = "Result path",
              kind = FieldKind.TEXT,
              defaultValue = "\"" + RESULT_PATH + "\"",
              help =
                  "Where Home Assistant's answer is written. Must be under payload. When"
                      + " simulated, what would be sent.")
          String resultPath) {}

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    Config c = host.config();
    String op = Support.blank(c.operation()) ? CALL_ACTION : c.operation();
    JsonNode result;
    try (Api api = Api.of(host, c.instance(), com.modcron.kit.KitHttp.MAX_TRIES)) {
      result =
          switch (op) {
            case CALL_ACTION -> callAction(in, c, api);
            case GET_STATE -> getState(in, c, api);
            case GET_STATES -> getStates(in, c, api);
            case FIRE_EVENT -> fireEvent(in, c, api);
            case RENDER_TEMPLATE -> renderTemplate(in, c, api);
            default -> throw new NodeError("Unknown operation '" + op + "'");
          };
    }
    return Outputs.to("out", Support.write(in, c.resultPath(), result));
  }

  // ---------------------------------------------------------------- operations

  private JsonNode callAction(Message in, Config c, Api api) throws NodeError {
    String action = Support.required(c.action(), in, "action to call");
    int dot = action.indexOf('.');
    if (dot <= 0
        || !Support.WORD.matcher(action.substring(0, dot)).matches()
        || !Support.WORD.matcher(action.substring(dot + 1)).matches()) {
      throw new NodeError(
          "The action must be a domain, a dot and a name in lower case, such as light.turn_on, not '"
              + Support.cut(action, 60)
              + "'");
    }
    ObjectNode body = Support.F.objectNode();
    JsonNode data = Support.renderJson(c.data(), in);
    if (data != null && !data.isNull()) {
      if (!data.isObject()) {
        throw new NodeError("Data must be a JSON object, not " + data.getNodeType().toString().toLowerCase(Locale.ROOT));
      }
      body.setAll((ObjectNode) data);
    }
    target(body, "entity_id", Support.list(c.entities(), in), true);
    target(body, "area_id", Support.list(c.areas(), in), false);
    target(body, "device_id", Support.list(c.devices(), in), false);
    boolean response = Boolean.TRUE.equals(c.returnResponse());
    String path =
        "/api/services/" + action.substring(0, dot) + "/" + action.substring(dot + 1)
            + (response ? "?return_response" : "");
    if (api.simulating()) {
      return simulated("POST", path, body);
    }
    return api.post(path, body);
  }

  /** Puts a target list into the body; refuses a clash with what Data already holds. */
  private static void target(ObjectNode body, String key, List<String> ids, boolean entities)
      throws NodeError {
    if (ids.isEmpty()) {
      return;
    }
    if (body.has(key)) {
      throw new NodeError(
          "Data already has "
              + key
              + ": give it in Data or in the "
              + (entities ? "Entities" : key.equals("area_id") ? "Areas" : "Devices")
              + " field, not both");
    }
    ArrayNode a = Support.F.arrayNode();
    ids.forEach(a::add);
    body.set(key, a);
  }

  private JsonNode getState(Message in, Config c, Api api) throws NodeError {
    String id = Support.required(c.entity(), in, "entity to read").toLowerCase(Locale.ROOT);
    if (!Support.ENTITY_ID.matcher(id).matches()) {
      throw new NodeError(
          "'" + Support.cut(id, 60) + "' is not an entity id (a domain, a dot and a name, such as"
              + " sensor.living_room_temperature)");
    }
    try {
      return api.get("/api/states/" + id);
    } catch (CallFailed e) {
      if (e.status() == 404) {
        throw new NodeError("Home Assistant has no entity '" + id + "'", e);
      }
      throw e;
    }
  }

  private JsonNode getStates(Message in, Config c, Api api) throws NodeError {
    Glob glob = Glob.of(Support.list(c.filterEntities(), in));
    Set<String> domains = new HashSet<>();
    if (c.domains() != null) {
      for (String d : c.domains()) {
        if (!Support.blank(d)) {
          domains.add(d.strip().toLowerCase(Locale.ROOT));
        }
      }
    }
    JsonNode all;
    try {
      all = api.get("/api/states");
    } catch (CallFailed e) {
      if (e.kind() == CallFailed.Kind.TOO_LARGE) {
        throw new NodeError(
            e.getMessage() + ". Use get state for single entities, or render template to pick out only what you need.", e);
      }
      throw e;
    }
    if (!glob.any() && domains.isEmpty()) {
      return all;
    }
    ArrayNode out = Support.F.arrayNode();
    for (JsonNode s : all) {
      String id = s.path("entity_id").asString("");
      int dot = id.indexOf('.');
      if (!domains.isEmpty() && (dot < 0 || !domains.contains(id.substring(0, dot)))) {
        continue;
      }
      if (glob.matches(id)) {
        out.add(s);
      }
    }
    return out;
  }

  private JsonNode fireEvent(Message in, Config c, Api api) throws NodeError {
    String type = Support.required(c.eventType(), in, "event type");
    if (!Support.EVENT_TYPE.matcher(type).matches()) {
      throw new NodeError(
          "The event type '" + Support.cut(type, 60) + "' may hold only letters, digits, _ . : and - (up to 100)");
    }
    JsonNode data = Support.renderJson(c.data(), in);
    if (data != null && !data.isNull() && !data.isObject()) {
      throw new NodeError("Data must be a JSON object, not " + data.getNodeType().toString().toLowerCase(Locale.ROOT));
    }
    String path = "/api/events/" + type;
    if (api.simulating()) {
      return simulated("POST", path, data == null ? Support.F.objectNode() : data);
    }
    return api.post(path, data == null || data.isNull() ? Support.F.objectNode() : data);
  }

  private JsonNode renderTemplate(Message in, Config c, Api api) throws NodeError {
    if (Support.blank(c.template())) {
      throw new NodeError("There is no template to render");
    }
    ObjectNode body = Support.F.objectNode().put("template", c.template());
    JsonNode vars = Support.renderJson(c.variables(), in);
    if (vars != null && !vars.isNull()) {
      if (!vars.isObject()) {
        throw new NodeError("Variables must be a JSON object, not " + vars.getNodeType().toString().toLowerCase(Locale.ROOT));
      }
      body.set("variables", vars);
    }
    String text = api.postForText("/api/template", body);
    if (!Boolean.TRUE.equals(c.asJson())) {
      return Support.F.stringNode(text);
    }
    try {
      return Api.JSON.readTree(text);
    } catch (RuntimeException e) {
      throw new NodeError(
          "The template rendered text that is not JSON (use | tojson for a list or an object): "
              + Support.cut(text, 80));
    }
  }

  /** What a simulated call would send. */
  private static JsonNode simulated(String method, String path, JsonNode body) {
    ObjectNode r = Support.F.objectNode();
    r.put("simulated", true);
    ObjectNode would = r.putObject("wouldSend");
    would.put("method", method).put("path", path);
    would.set("body", body);
    return r;
  }

  // ---------------------------------------------------------------- the draft check

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String op = Support.blank(c.operation()) ? CALL_ACTION : c.operation();
    if (!OPERATIONS.contains(op)) {
      problems.add(Problem.error("operation", "Choose one of: " + String.join(", ", OPERATIONS) + "."));
      return problems;
    }
    Support.checkResultPath(c.resultPath(), problems);
    switch (op) {
      case CALL_ACTION -> {
        if (Support.blank(c.action())) {
          problems.add(Problem.error("action", "Give the action, such as light.turn_on."));
        } else if (!c.action().contains("{{") && !c.action().strip().matches("[a-z0-9_]+\\.[a-z0-9_]+")) {
          problems.add(
              Problem.error(
                  "action",
                  "An action is a domain, a dot and a name in lower case, such as light.turn_on."));
        }
        Support.checkTemplate("action", c.action(), problems);
        for (String[] f :
            new String[][] {{"entities"}, {"areas"}, {"devices"}}) {
          List<String> l = f[0].equals("entities") ? c.entities() : f[0].equals("areas") ? c.areas() : c.devices();
          if (l != null) {
            l.forEach(e -> Support.checkTemplate(f[0], e, problems));
          }
        }
        if (c.entities() != null) {
          for (String e : c.entities()) {
            if (!Support.blank(e)
                && !e.contains("{{")
                && !e.strip().equals("all")
                && !Support.ENTITY_ID.matcher(e.strip()).matches()) {
              problems.add(
                  Problem.error(
                      "entities",
                      "'" + Support.cut(e.strip(), 40) + "' is not an entity id (such as light.kitchen)."));
            }
          }
        }
        dataProblems(c.data(), problems);
        if (c.data() != null
            && c.data().isObject()
            && c.data().has("entity_id")
            && c.entities() != null
            && c.entities().stream().anyMatch(e -> !Support.blank(e))) {
          problems.add(
              Problem.error("data", "Data has entity_id and so does Entities: give it in one of them."));
        }
      }
      case GET_STATE -> {
        if (Support.blank(c.entity())) {
          problems.add(Problem.error("entity", "Give the entity's id."));
        }
        Support.checkTemplate("entity", c.entity(), problems);
      }
      case GET_STATES -> {
        if (c.filterEntities() != null) {
          for (String e : c.filterEntities()) {
            if (!Support.blank(e) && !e.contains("{{")) {
              String p = Glob.problem(e);
              if (p != null) {
                problems.add(Problem.error("filterEntities", "'" + Support.cut(e.strip(), 40) + "' " + p + "."));
              }
            }
            Support.checkTemplate("filterEntities", e, problems);
          }
        }
      }
      case FIRE_EVENT -> {
        if (Support.blank(c.eventType())) {
          problems.add(Problem.error("eventType", "Give the event's type."));
        } else if (!c.eventType().contains("{{") && !Support.EVENT_TYPE.matcher(c.eventType().strip()).matches()) {
          problems.add(
              Problem.error("eventType", "An event type has only letters, digits, _ . : and - (up to 100)."));
        }
        Support.checkTemplate("eventType", c.eventType(), problems);
        dataProblems(c.data(), problems);
      }
      case RENDER_TEMPLATE -> {
        if (Support.blank(c.template())) {
          problems.add(Problem.error("template", "Give the template to render."));
        }
        if (c.variables() != null && !c.variables().isNull() && !c.variables().isObject()) {
          problems.add(Problem.error("variables", "Variables must be a JSON object."));
        }
        Support.checkTemplates("variables", c.variables(), problems);
      }
      default -> {}
    }
    return problems;
  }

  private static void dataProblems(JsonNode data, List<Problem> problems) {
    if (data != null && !data.isNull() && !data.isObject()) {
      problems.add(Problem.error("data", "Data must be a JSON object."));
    }
    Support.checkTemplates("data", data, problems);
  }

  @Override
  public boolean skipsTlsChecks(Config c, com.modcron.node.ServiceView services) {
    HomeAssistantInstance i = c.instance() == null ? null : services.service(c.instance(), HomeAssistantInstance.class);
    return i != null && i.unverified();
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.kit.FlowBusy;
import com.modcron.kit.Why;
import com.modcron.node.ConnectionNeed;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeType;
import com.modcron.node.Overloaded;
import com.modcron.node.Problem;
import com.modcron.node.Registration;
import com.modcron.node.ServiceView;
import com.modcron.node.TlsTrust;
import com.modcron.node.TriggerDisabled;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.WebSocketConnection;
import com.modcron.node.WebSocketHandler;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Home Assistant In: what happens in a Home Assistant, one Modcron message each, over Home
 * Assistant's WebSocket API: the state changes of entities (named by id or pattern, with filters),
 * or the events of one type on its event bus. The node signs in with the service's access token,
 * subscribes, and when the connection is lost connects again after a growing wait, raising its
 * alarm, signs in and subscribes again; it sends nothing twice.
 *
 * <p>Home Assistant does not replay what happened while the connection was down: a change in the
 * gap is not sent. The help says so.
 *
 * <p>One clock does everything that waits (the engine's schedule, every quarter second): the wait
 * before a new try, the time limits on signing in and subscribing, the pings that find a silent
 * connection, and the release of held state changes at the end of their rate-limit window.
 */
@NodeType(
    id = "home-assistant-in",
    name = "Home Assistant In",
    category = "home-assistant",
    icon = "home",
    takesOutsideInput = true,
    description =
        "Receives what happens in a Home Assistant, one Modcron message each, over Home"
            + " Assistant's WebSocket API; the server needs no address Home Assistant can reach."
            + " state changes: the changes of entities named by id or pattern (light.kitchen,"
            + " sensor.*_power; none named: every entity), sent only when the state itself"
            + " changes or, if chosen, when any attribute does (or only the attributes named),"
            + " and only those that match the From, To and attribute filters. events: the events of"
            + " one type on Home Assistant's event bus (call_service, automation_triggered, a"
            + " custom one), with an optional filter on the event's data. A state change message"
            + " says the entity, the new and previous state, the attributes, which attributes"
            + " changed (from and to) and Home Assistant's context, which says who or what caused"
            + " it; an event message says the type, the data and the context. A busy Home"
            + " Assistant can change one entity many times a second: for each entity at most one"
            + " state change is sent in the number of seconds given in Seconds between messages"
            + " (1 by default), the first at once, and what happens in between is merged into the"
            + " latest, which is sent when the time is up and says how many were merged (events"
            + " are never merged). When the connection is lost the node says so in its alarm,"
            + " connects again after 1, 2, 4 ... up to 60 seconds, signs in and subscribes again,"
            + " and never sends a change twice. Home Assistant does not replay what happened while"
            + " the connection was down, so after a reconnect the node reads the current states"
            + " and sends those that differ from the last one it sent (for the entities named, or"
            + " if none are, those it has heard before), marked catchUp: true (what it sent is saved"
            + " every 10 seconds and at a clean stop at once, so after a crash the last few seconds'"
            + " changes may be sent again, marked catchUp); several changes"
            + " inside the gap are one, the latest, and at most 1,000 are sent (the node log says"
            + " if more changed). A refused access"
            + " token raises the alarm at once, in words that name the token in the service, and"
            + " is asked again after 5, 10, 20 ... up to 300 seconds. A"
            + " silent connection (no answer to a ping) is closed and made again. When the flow is"
            + " too busy to take a message, the message is dropped and the alarm says how many."
            + Help.NOT_TRIED)
public class HomeAssistantIn implements TriggerNode<HomeAssistantIn.Config> {

  static final String STATE_CHANGES = "state changes";
  static final String EVENTS = "events";
  static final String STATE = "state";
  static final String STATE_OR_ATTRIBUTES = "state or attributes";

  public record Config(
      @Field(
              label = "Home Assistant",
              kind = FieldKind.SERVICE,
              serviceType = "home-assistant",
              required = true,
              help = Help.INSTANCE)
          String instance,
      @Field(
              label = "Listen for",
              kind = FieldKind.SELECT,
              options = {STATE_CHANGES, EVENTS},
              defaultValue = "\"" + STATE_CHANGES + "\"",
              required = true,
              help =
                  "state changes: the changes of entities' states. events: the events of one type"
                      + " on Home Assistant's event bus.")
          String listenFor,
      @Field(
              label = "Entities",
              kind = FieldKind.LIST,
              showWhen = "listenFor=" + STATE_CHANGES,
              help =
                  "Optional. The entities to hear: ids (light.kitchen) or patterns (light.*,"
                      + " sensor.*_power, *.hall_*; * is any run of characters, ? one). Empty:"
                      + " every entity, which on a busy Home Assistant is a lot: the rate limit"
                      + " below keeps it bounded, but name what the flow needs.")
          List<String> entities,
      @Field(
              label = "Send when",
              kind = FieldKind.SELECT,
              options = {STATE, STATE_OR_ATTRIBUTES},
              defaultValue = "\"" + STATE + "\"",
              showWhen = "listenFor=" + STATE_CHANGES,
              help =
                  "state: only when the state itself changes (on to off, 21.5 to 21.7); a change"
                      + " of attributes alone (a light's brightness while it stays on) is not sent."
                      + " state or attributes: also when attributes change.")
          String sendWhen,
      @Field(
              label = "Only these attributes",
              kind = FieldKind.LIST,
              showWhen = "sendWhen=" + STATE_OR_ATTRIBUTES,
              help =
                  "Optional. Names of attributes (brightness, battery_level): a change of an"
                      + " attribute is sent only if it is one of these. The state itself changing"
                      + " is always sent. Empty: a change of any attribute.")
          List<String> attributes,
      @Field(
              label = "From state",
              showWhen = "listenFor=" + STATE_CHANGES,
              help =
                  "Optional. Only changes from this state, such as off. Home Assistant's states are"
                      + " texts: on, off, home, unavailable, 21.5.")
          String fromState,
      @Field(
              label = "To state",
              showWhen = "listenFor=" + STATE_CHANGES,
              help = "Optional. Only changes to this state, such as on (or unavailable).")
          String toState,
      @Field(
              label = "Attributes equal",
              kind = FieldKind.KEY_VALUE,
              showWhen = "listenFor=" + STATE_CHANGES,
              help =
                  "Optional. Only changes after which these attributes have these values: name and"
                      + " value, such as device_class and motion. Compared as text.")
          Map<String, String> attributesEqual,
      @Field(
              label = "Seconds between messages",
              kind = FieldKind.NUMBER,
              defaultValue = "1",
              showWhen = "listenFor=" + STATE_CHANGES,
              help =
                  "The rate limit for one entity: 0 to 3600 seconds. A change is sent at once if the"
                      + " entity has been quiet that long; changes inside the time are merged into"
                      + " the latest, which is sent when the time is up and says how many it merged"
                      + " (coalesced). 0 sends every change. Entities are limited each on its own."
                      + " Up to 1,000 entities may be waiting at once and 15,000 are remembered;"
                      + " past that a change is dropped and the node log says so.")
          Integer minSeconds,
      @Field(
              label = "Event type",
              showWhen = "listenFor=" + EVENTS,
              help =
                  "The type of event to hear, such as call_service, automation_triggered,"
                      + " zha_event or one of your own. Letters, digits, _ . : and -. Choosing"
                      + " state_changed here gives Home Assistant's raw events; use state changes"
                      + " for those.")
          String eventType,
      @Field(
              label = "Event data equals",
              kind = FieldKind.KEY_VALUE,
              showWhen = "listenFor=" + EVENTS,
              help =
                  "Optional. Only events whose data has these top-level keys with these values:"
                      + " name and value, such as domain and light. Compared as text.")
          Map<String, String> eventData) {}

  // ----------------------------------------------------------------- timing and bounds

  /** How often the clock ticks. */
  static final Duration TICK = Duration.ofMillis(250);

  /** How long Home Assistant has to answer each step of connecting. */
  static final Duration STEP_TIME = Duration.ofSeconds(15);

  /** Silence after which a ping is sent. */
  static final Duration PING_AFTER = Duration.ofSeconds(30);

  /** How long a ping may stay unanswered. */
  static final Duration PONG_WITHIN = Duration.ofSeconds(15);

  /** How long a subscription must stand before the waits start again from 1 s and the alarm ends. */
  static final Duration STABLE = Duration.ofSeconds(30);

  /** Failed tries in a row after which a node that cannot connect raises its alarm. */
  static final int FAILURES_BEFORE_ALARM = 3;

  /** The longest wait after a refused access token: it is not a crash, so it is asked again slowly. */
  static final long REFUSED_TOKEN_MAX_SECONDS = 300;

  /** The most states a catch-up after a reconnect sends; more are said in words and not sent. */
  static final int CATCH_UP_MAX = 1_000;

  /** Working memory asked for what the node keeps (the entities it remembers and holds). */
  static final long LEASE_BYTES = 4L * 1024 * 1024;

  /** Tries at the catch-up read of the states when the server has no working memory for it now (waits of 5, 20, 45 s). */
  static final int CATCH_UP_TRIES = 4;

  /** Node context key of the stamps of the last changes sent: {"entities": {id: hash}}. */
  static final String SENT_KEY = "homeassistant.sent";

  /** How often what was sent is saved, when anything is new. */
  static final Duration SAVE_EVERY = Duration.ofSeconds(10);

  private static final int ALARM_MAX = 200;

  /** Dropped changes logged one by one before only some are. */
  private static final int LOGGED = 10;

  // ----------------------------------------------------------------- state

  private enum Stage {
    CONNECTING,
    WAIT_AUTH_REQUIRED,
    WAIT_AUTH_OK,
    WAIT_SUBSCRIBED,
    LISTENING
  }

  /** One connection's life. Its callbacks are ignored once it is not the current one. */
  private final class Session {
    final String id = Long.toString(sessions++);
    volatile WebSocketConnection connection;
    Registration registration;
    Stage stage = Stage.CONNECTING;
    Instant stageEnds;
    Instant lastFrame;
    Instant pingSent;
    int nextId = 1;
    int subscription;
    int pingId;
    boolean dead;
    String haVersion = "";
  }

  private final Object lock = new Object();
  private long sessions; // guarded by lock
  private Session current; // guarded by lock
  private boolean stopped; // guarded by lock
  private int notSetUpTries; // guarded by lock
  private volatile boolean statusSaid;
  private Instant reconnectAt; // guarded by lock; null: no try waits
  private Instant listeningSince; // guarded by lock
  private boolean everListened; // guarded by lock: a later subscription is a reconnect
  private Registration clock;
  private MemoryLease lease;

  private int attempt; // guarded by lock: tries so far in this run of trouble
  private int failuresInRow; // guarded by lock
  private int refusalsInRow; // guarded by lock: access tokens refused in a row
  private int serverRefusals; // guarded by lock
  private String lastSaid = ""; // guarded by lock: what Home Assistant said when it refused the token
  private Instant notConnectedSince; // guarded by lock
  private volatile boolean alarmUp; // written under lock; read without it (lock order: lock, then busyLock, never the reverse)

  private volatile Limiter limiter = new Limiter(0);
  private Instant nextSave; // guarded by lock
  private boolean contextFullSaid; // guarded by lock
  private volatile boolean canHold;
  private final java.util.Set<String> recentEvents = new LinkedHashSet<>(); // guarded by itself
  private static final int RECENT_EVENTS = 1_024;

  private final FlowBusy busy = new FlowBusy();
  private final Object busyLock = new Object();
  private boolean busyUp; // guarded by busyLock
  private int busyDropped; // guarded by busyLock
  private Instant busySince; // guarded by busyLock
  private Instant busyAlarmAt; // guarded by busyLock
  static final Duration BUSY_ALARM_EVERY = Duration.ofSeconds(10);

  private volatile long dropped;
  private volatile long repeats;
  private volatile long unreadable;

  private volatile TriggerHost<Config> host;
  private volatile Matcher matcher;

  // ----------------------------------------------------------------- the draft check

  @Override
  public List<Problem> validate(Config c, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String listen = listenFor(c);
    if (!List.of(STATE_CHANGES, EVENTS).contains(listen)) {
      problems.add(Problem.error("listenFor", "Choose state changes or events."));
      return problems;
    }
    if (listen.equals(STATE_CHANGES)) {
      if (c.entities() != null) {
        for (String e : c.entities()) {
          if (!Support.blank(e)) {
            String p = Glob.problem(e);
            if (p != null) {
              problems.add(Problem.error("entities", "'" + Support.cut(e.strip(), 40) + "' " + p + "."));
            }
          }
        }
      }
      if (c.sendWhen() != null && !List.of(STATE, STATE_OR_ATTRIBUTES).contains(c.sendWhen())) {
        problems.add(Problem.error("sendWhen", "Send when is 'state' or 'state or attributes'."));
      }
      if (c.minSeconds() != null && (c.minSeconds() < 0 || c.minSeconds() > 3600)) {
        problems.add(Problem.error("minSeconds", "From 0 to 3600 seconds."));
      }
      if (c.attributesEqual() != null && c.attributesEqual().keySet().stream().anyMatch(Support::blank)) {
        problems.add(Problem.error("attributesEqual", "An attribute needs a name."));
      }
      if (c.entities() == null || c.entities().stream().allMatch(Support::blank)) {
        problems.add(
            Problem.warning(
                "entities",
                "No entities named: every state change in Home Assistant is heard. The rate limit"
                    + " keeps it bounded, but name what the flow needs."));
      }
    } else {
      if (Support.blank(c.eventType())) {
        problems.add(Problem.error("eventType", "Give the type of event to hear."));
      } else if (!Support.EVENT_TYPE.matcher(c.eventType().strip()).matches()) {
        problems.add(
            Problem.error("eventType", "An event type has only letters, digits, _ . : and - (up to 100)."));
      }
      if (c.eventData() != null && c.eventData().keySet().stream().anyMatch(Support::blank)) {
        problems.add(Problem.error("eventData", "A data key needs a name."));
      }
    }
    return problems;
  }

  static String listenFor(Config c) {
    return Support.blank(c.listenFor()) ? STATE_CHANGES : c.listenFor();
  }

  @Override
  public List<ConnectionNeed> connections(Config c, ServiceView services) {
    HomeAssistantInstance i = c.instance() == null ? null : services.service(c.instance(), HomeAssistantInstance.class);
    if (i == null || i.addressProblem() != null) {
      return List.of();
    }
    return List.of(ConnectionNeed.outboundWebSocket(i.base().toLowerCase(Locale.ROOT).startsWith("https:")));
  }

  @Override
  public boolean skipsTlsChecks(Config c, ServiceView services) {
    HomeAssistantInstance i = c.instance() == null ? null : services.service(c.instance(), HomeAssistantInstance.class);
    return i != null && i.unverified();
  }

  // ----------------------------------------------------------------- start and stop

  @Override
  public void start(TriggerHost<Config> h) {
    host = h;
    Config c = h.config();
    matcher = new Matcher(c);
    int seconds = c.minSeconds() == null ? 1 : Math.max(0, Math.min(3600, c.minSeconds()));
    limiter = new Limiter(listenFor(c).equals(STATE_CHANGES) ? seconds * 1000L : 0);
    synchronized (lock) {
      stopped = false;
      attempt = 0;
      failuresInRow = 0;
      refusalsInRow = 0;
      serverRefusals = 0;
      notConnectedSince = null;
      alarmUp = false;
      reconnectAt = null;
      current = null;
      everListened = false;
    }
    boolean restored = matcher.states && load(h);
    synchronized (lock) {
      everListened = restored;
      nextSave = h.now().plus(SAVE_EVERY);
    }
    reserve(h);
    clock = h.schedule().every(TICK, run -> tick());
    connect();
  }

  @Override
  public void stop(TriggerHost<Config> h) {
    Registration toClose = null;
    Registration tick;
    MemoryLease l;
    synchronized (lock) {
      stopped = true;
      reconnectAt = null;
      if (current != null) {
        current.dead = true;
        toClose = current.registration;
        current = null;
      }
      tick = clock;
      clock = null;
      l = lease;
      lease = null;
      canHold = false;
    }
    if (tick != null) {
      tick.close();
    }
    if (toClose != null) {
      toClose.close();
    }
    if (matcher != null && matcher.states) {
      save(h);
    }
    limiter.clear();
    if (l != null) {
      l.close();
    }
  }

  /**
   * Reads what an earlier run saved into the limiter: the stamps of the last changes sent, so a
   * restart or an upgrade can catch up. Nothing saved (the first start after install): nothing is
   * remembered, and nothing old is sent.
   */
  private boolean load(TriggerHost<Config> h) {
    JsonNode saved = h.context(com.modcron.node.Context.Level.NODE).get(SENT_KEY);
    if (saved == null || !saved.path("entities").isObject()) {
      return false;
    }
    int n = 0;
    for (Map.Entry<String, JsonNode> e : saved.path("entities").properties()) {
      try {
        limiter.restore(e.getKey(), Long.parseUnsignedLong(e.getValue().asString(""), 16));
        n++;
      } catch (NumberFormatException bad) {
        // not ours: left out
      }
    }
    if (n > 0) {
      h.log().info("Remembered the last change sent of " + Support.count(n, "entity").replace("entitys", "entities") + " from before the stop: they are caught up after connecting");
    }
    return n > 0;
  }

  /** Saves the stamps of the most recently sent changes (at most {@link #CATCH_UP_MAX}). */
  private void save(TriggerHost<Config> h) {
    Limiter l = limiter;
    if (!l.changed()) {
      return;
    }
    ObjectNode o = Support.F.objectNode();
    ObjectNode es = o.putObject("entities");
    l.snapshot(CATCH_UP_MAX).forEach((k, v) -> es.put(k, Long.toUnsignedString(v, 16)));
    try {
      h.context(com.modcron.node.Context.Level.NODE).set(SENT_KEY, o);
    } catch (com.modcron.node.ContextFull e) {
      synchronized (lock) {
        if (!contextFullSaid) {
          contextFullSaid = true;
          h.log().warn("The server's context is full, so what was last sent is not saved: after a restart the gap is not caught up (" + Why.of(e) + ")");
        }
      }
    }
  }

  /** Asks for the working memory of what the node keeps; without it, nothing is held back. */
  private void reserve(TriggerHost<Config> h) {
    if (lease != null) {
      return;
    }
    try {
      lease = h.memory().reserve(LEASE_BYTES);
      canHold = true;
    } catch (Overloaded e) {
      canHold = false;
      h.log().warn(
          "No working memory for holding back state changes ("
              + Why.of(e)
              + "): each is sent at its entity's turn or dropped, none is held until there is room");
    }
  }

  // ----------------------------------------------------------------- connecting

  /** Opens a connection: reads the service now, so a new token is used from here on. */
  private void connect() {
    TriggerHost<Config> h = host;
    Session s;
    synchronized (lock) {
      if (stopped) {
        return;
      }
      reconnectAt = null;
      s = new Session();
      s.stageEnds = h.now().plus(STEP_TIME);
      current = s;
    }
    if (lease == null) {
      reserve(h);
    }
    try {
      HomeAssistantInstance i = Api.instance(h, h.config().instance());
      Registration r =
          h.webSocket()
              .connect(
                  i.webSocketAddress(),
                  Map.of(),
                  handler(s),
                  i.unverified() ? TlsTrust.UNVERIFIED : TlsTrust.VERIFIED);
      synchronized (lock) {
        s.registration = r;
        if (s.dead || stopped) {
          r.close();
        }
      }
    } catch (com.modcron.kit.NotSetUp waiting) {
      // waiting for a person, nothing is wrong: the node's status says so, no alarm, no counting
      Registration r;
      synchronized (lock) {
        if (s.dead || stopped) {
          return;
        }
        s.dead = true;
        r = s.registration;
        if (current == s) {
          current = null;
        }
        reconnectAt = host.now().plusSeconds(Math.min(60, 5L << Math.min(notSetUpTries++, 4)));
      }
      host.statusText(waiting.getMessage());
      statusSaid = true;
      if (r != null) {
        r.close();
      }
    } catch (Exception e) {
      String why = Support.withoutAddresses(Why.of(e));
      h.log().warn("Cannot connect to Home Assistant: " + why);
      lost(s, "could not connect: " + why);
    }
  }

  private WebSocketHandler handler(Session s) {
    return new WebSocketHandler() {
      @Override
      public void opened(WebSocketConnection connection) {
        synchronized (lock) {
          if (s.dead) {
            return;
          }
          s.connection = connection;
          s.stage = Stage.WAIT_AUTH_REQUIRED;
          s.lastFrame = host.now();
          s.stageEnds = host.now().plus(STEP_TIME);
        }
      }

      @Override
      public void text(WebSocketConnection connection, String text) {
        frame(s, text);
      }

      @Override
      public void binary(WebSocketConnection connection, byte[] data) {
        // Home Assistant speaks in text frames.
      }

      @Override
      public void closed(WebSocketConnection connection, int code, String reason) {
        closedBy(s, code, reason);
      }
    };
  }

  private void closedBy(Session s, int code, String reason) {
    boolean refusal =
        code == WebSocketHandler.REFUSED_BY_SERVER
            && reason != null
            && reason.stripLeading().startsWith("too many outbound WebSocket connections");
    String r = reason == null ? "" : reason.strip();
    boolean couldNot = r.startsWith("could not connect") || (code == 1006 && !r.isBlank() && s.stage == Stage.CONNECTING);
    String why;
    synchronized (lock) {
      if (s.dead) {
        return;
      }
      why =
          switch (s.stage) {
            case CONNECTING -> couldNot ? r : "closed before it was open (" + code + (r.isEmpty() ? "" : " " + r) + ")";
            case WAIT_AUTH_REQUIRED, WAIT_AUTH_OK -> "Home Assistant closed the connection before signing in ("
                + code + (r.isEmpty() ? "" : " " + r) + ")";
            default -> "closed with " + code + (r.isEmpty() ? "" : " " + r);
          };
    }
    if (refusal) {
      refused(s, r);
    } else {
      lost(s, Support.withoutAddresses(why));
    }
  }

  // ----------------------------------------------------------------- the conversation

  private void frame(Session s, String text) {
    JsonNode m;
    try {
      m = Api.JSON.readTree(text);
    } catch (RuntimeException e) {
      unreadable++;
      if (unreadable <= LOGGED) {
        host.log().warn("Home Assistant sent a frame that is not JSON; it was ignored");
      }
      return;
    }
    String type = m.path("type").asString("");
    String forward = null; // an event for the flow, handled outside the lock
    Runnable after = null; // what must happen outside the lock
    synchronized (lock) {
      if (s.dead || current != s) {
        return;
      }
      s.lastFrame = host.now();
      switch (type) {
        case "auth_required" -> {
          s.haVersion = m.path("ha_version").asString("");
          if (s.stage != Stage.WAIT_AUTH_REQUIRED) {
            return;
          }
          signIn(s);
        }
        case "auth_ok" -> {
          if (s.stage != Stage.WAIT_AUTH_OK) {
            return;
          }
          if (!m.path("ha_version").asString("").isEmpty()) {
            s.haVersion = m.path("ha_version").asString();
          }
          subscribe(s);
        }
        case "auth_invalid" -> {
          String why = m.path("message").asString("").strip();
          after = () -> authRefused(s, why);
        }
        case "result" -> {
          if (m.path("id").asInt(-1) == s.subscription && s.stage == Stage.WAIT_SUBSCRIBED) {
            if (m.path("success").asBoolean(false)) {
              listening(s);
            } else {
              String code = m.path("error").path("code").asString("");
              String msg = m.path("error").path("message").asString("");
              subscriptionRefused(s, (msg.isEmpty() ? "no reason given" : msg) + (code.isEmpty() ? "" : " (" + code + ")"));
            }
          }
        }
        case "pong" -> {
          if (m.path("id").asInt(-1) == s.pingId) {
            s.pingSent = null;
          }
        }
        case "event" -> {
          if (s.stage == Stage.LISTENING && m.path("id").asInt(-1) == s.subscription) {
            forward = text;
          }
        }
        default -> {}
      }
    }
    if (after != null) {
      after.run();
    }
    if (forward != null) {
      event(m.path("event"), forward);
    }
  }

  /** Sends the access token. Called with the lock held. */
  private void signIn(Session s) {
    try {
      HomeAssistantInstance i = Api.instance(host, host.config().instance());
      ObjectNode auth = Support.F.objectNode();
      auth.put("type", "auth").put("access_token", i.token().strip());
      s.stage = Stage.WAIT_AUTH_OK;
      s.stageEnds = host.now().plus(STEP_TIME);
      if (!s.connection.send(auth.toString())) {
        later(() -> lost(s, "could not send the access token: the connection is closed"));
      }
    } catch (com.modcron.node.NodeError e) {
      later(() -> lost(s, Why.of(e)));
    }
  }

  private void subscribe(Session s) {
    Config c = host.config();
    ObjectNode sub = Support.F.objectNode();
    s.subscription = s.nextId++;
    sub.put("id", s.subscription).put("type", "subscribe_events");
    sub.put("event_type", listenFor(c).equals(STATE_CHANGES) ? "state_changed" : c.eventType().strip());
    s.stage = Stage.WAIT_SUBSCRIBED;
    s.stageEnds = host.now().plus(STEP_TIME);
    if (!s.connection.send(sub.toString())) {
      later(() -> lost(s, "could not subscribe: the connection is closed"));
    }
  }

  /** The subscription stands: the node is listening. Called with the lock held. */
  private void listening(Session s) {
    s.stage = Stage.LISTENING;
    s.stageEnds = null;
    listeningSince = host.now();
    refusalsInRow = 0;
    notSetUpTries = 0;
    if (statusSaid) {
      statusSaid = false;
      host.statusText(null); // it is set up now
    }
    boolean again = everListened;
    everListened = true;
    if (again && matcher.states) {
      later(() -> catchUp(s, 1));
    }
    host.log().info("Listening to Home Assistant" + (s.haVersion.isEmpty() ? "" : " " + s.haVersion)
        + (listenFor(host.config()).equals(STATE_CHANGES) ? " for state changes" : " for " + host.config().eventType().strip() + " events"));
  }

  /** Runs something outside the lock (the callers hold it). */
  private void later(Runnable r) {
    Thread.ofVirtual().start(r);
  }

  // ----------------------------------------------------------------- trouble

  /** The connection is gone or never was: try again after the wait. */
  private void lost(Session s, String why) {
    Registration r;
    synchronized (lock) {
      if (s.dead || stopped) {
        return;
      }
      s.dead = true;
      r = s.registration;
      if (current == s) {
        current = null;
      }
      listeningSince = null;
      failuresInRow++;
      retry("Not connected to Home Assistant", why, false);
    }
    if (r != null) {
      r.close();
    }
  }

  /** Home Assistant did not accept the access token: the alarm at once, and a slow wait. */
  private void authRefused(Session s, String why) {
    Registration r;
    synchronized (lock) {
      if (s.dead || stopped) {
        return;
      }
      s.dead = true;
      r = s.registration;
      if (current == s) {
        current = null;
      }
      listeningSince = null;
      lastSaid = why;
      refusalsInRow++;
      retryAfterRefusal(
          "Home Assistant did not accept the access token"
              + (why.isEmpty() ? "" : " (it said: " + Support.cut(why, 80) + ")")
              + ". Make a new long-lived access token in Home Assistant and put it in the Home Assistant service");
    }
    if (r != null) {
      r.close();
    }
  }

  /** Home Assistant refused to subscribe (the token's user may not listen, say). Lock held. */
  private void subscriptionRefused(Session s, String why) {
    Registration r = s.registration;
    s.dead = true;
    if (current == s) {
      current = null;
    }
    listeningSince = null;
    failuresInRow++;
    retry(
        "Home Assistant refused the subscription",
        why + ". The user the access token belongs to may not listen to this",
        true);
    if (r != null) {
      Thread.ofVirtual().start(r::close);
    }
  }

  /** This server refused the connection for want of memory: wait longer. */
  private void refused(Session s, String reason) {
    Registration r;
    synchronized (lock) {
      if (s.dead || stopped) {
        return;
      }
      s.dead = true;
      r = s.registration;
      if (current == s) {
        current = null;
      }
      listeningSince = null;
      serverRefusals++;
      retry(
          "Refused by this server (its outbound WebSocket connections use too much of its memory)",
          reason.isBlank() ? "no reason given" : Support.cut(reason, 100),
          true);
    }
    if (r != null) {
      r.close();
    }
  }

  /** Schedules the next try and says so. Called with the lock held. */
  private void retry(String what, String why, boolean alarmNow) {
    if (notConnectedSince == null) {
      notConnectedSince = host.now();
    }
    boolean long_ = serverRefusals > 0;
    long base = long_ ? Math.min(300, 1L << Math.min(attempt, 9)) : Math.min(60, 1L << Math.min(attempt, 6));
    attempt++;
    long millis = long_ ? Math.round(base * 1000 * (0.8 + 0.4 * ThreadLocalRandom.current().nextDouble())) : base * 1000;
    reconnectAt = host.now().plusMillis(millis);
    long wait = Math.max(1, Math.round(millis / 1000.0));
    host.log().warn(Support.withoutAddresses(what + ": " + why) + "; connecting again in " + wait + " s");
    if (alarmNow || failuresInRow >= FAILURES_BEFORE_ALARM || serverRefusals > 0 || alarmUp) {
      raiseNotConnected(what.startsWith("Not connected") ? why : what + ": " + why, wait);
    }
  }

  /** After a refused token: the alarm at once, and 5, 10, 20 ... up to 300 seconds. Lock held. */
  private void retryAfterRefusal(String words) {
    if (notConnectedSince == null) {
      notConnectedSince = host.now();
    }
    long wait = Math.min(REFUSED_TOKEN_MAX_SECONDS, 5L << Math.min(attempt, 6));
    attempt++;
    reconnectAt = host.now().plusSeconds(wait);
    host.log().warn(words + "; trying again in " + wait + " s (refused " + refusalsInRow + (refusalsInRow == 1 ? " time" : " times") + " in a row)");
    alarm(
        "Home Assistant refused the access token"
            + (lastSaid.isEmpty() ? "" : " (" + Support.cut(lastSaid, 60) + ")")
            + ": make a new long-lived token and put it in the Home Assistant service. Trying again in "
            + wait
            + " s");
  }

  private void raiseNotConnected(String why, long wait) {
    String text =
        "Not connected since "
            + java.time.format.DateTimeFormatter.ofPattern("HH:mm:ss").withZone(java.time.ZoneOffset.UTC).format(notConnectedSince)
            + " UTC: "
            + Support.withoutAddresses(why)
            + ". Trying again in "
            + wait
            + " s (attempt "
            + attempt
            + ")";
    alarm(text);
  }

  private void alarm(String text) {
    alarmUp = true;
    try {
      host.alarm(text.length() > ALARM_MAX ? text.substring(0, ALARM_MAX - 1) + "\u2026" : text);
    } catch (TriggerDisabled e) {
      // a stale host refuses alarms: the node was replaced
    }
  }

  private void clearAlarm() {
    try {
      host.clearAlarm();
    } catch (TriggerDisabled e) {
      // a stale host refuses alarms: the node was replaced
    }
  }

  // ----------------------------------------------------------------- the clock

  private void tick() {
    Instant now = host.now();
    boolean connectNow = false;
    synchronized (lock) {
      if (stopped) {
        return;
      }
      if (reconnectAt != null && !now.isBefore(reconnectAt)) {
        connectNow = true;
      }
      Session s = current;
      if (s != null && !s.dead) {
        if (s.stage != Stage.LISTENING && s.stageEnds != null && now.isAfter(s.stageEnds)) {
          String step =
              switch (s.stage) {
                case CONNECTING -> "did not open the connection";
                case WAIT_AUTH_REQUIRED -> "did not ask for the access token";
                case WAIT_AUTH_OK -> "did not answer the access token";
                default -> "did not answer the subscription";
              };
          later(() -> lost(s, "Home Assistant " + step + " within " + STEP_TIME.toSeconds() + " s"));
          s.stageEnds = null;
        } else if (s.stage == Stage.LISTENING) {
          if (s.pingSent != null && now.isAfter(s.pingSent.plus(PONG_WITHIN))) {
            s.pingSent = null;
            later(() -> lost(s, "the connection went silent: Home Assistant did not answer a ping in " + PONG_WITHIN.toSeconds() + " s"));
          } else if (s.pingSent == null && now.isAfter(s.lastFrame.plus(PING_AFTER))) {
            s.pingId = s.nextId++;
            s.pingSent = now;
            if (!s.connection.send("{\"id\":" + s.pingId + ",\"type\":\"ping\"}")) {
              later(() -> lost(s, "the connection is closed"));
            }
          }
          if (listeningSince != null && !now.isBefore(listeningSince.plus(STABLE))) {
            listeningSince = null;
            attempt = 0;
            failuresInRow = 0;
            serverRefusals = 0;
            notConnectedSince = null;
            if (alarmUp) {
              alarmUp = false;
              clearAlarmIfNotBusy();
            }
          }
        }
      }
    }
    if (connectNow) {
      connect();
    }
    boolean saveNow = false;
    synchronized (lock) {
      if (nextSave != null && !now.isBefore(nextSave) && matcher.states) {
        nextSave = now.plus(SAVE_EVERY);
        saveNow = true;
      }
    }
    if (saveNow) {
      save(host);
    }
    for (Limiter.Due d : limiter.due(now.toEpochMilli())) {
      try {
        JsonNode f = Api.JSON.readTree(d.frame());
        send(f.path("event"), d.merged(), f.path("catchUp").asBoolean(false));
      } catch (RuntimeException e) {
        host.log().warn("A held state change could not be sent: " + Why.of(e));
      }
    }
  }

  // ----------------------------------------------------------------- after a gap

  private boolean stillCurrent(Session s) {
    synchronized (lock) {
      return !stopped && !s.dead && current == s;
    }
  }

  /**
   * After a reconnect: Home Assistant does not replay what happened while the connection was down,
   * so the current states are read and those that differ from the last one sent are sent, marked
   * catchUp. With entities named, every one that matches; with none named, only entities heard
   * before (every entity of a Home Assistant is too many to guess at). Several changes in the gap
   * are one, the latest. At most {@link #CATCH_UP_MAX} are sent; the rest are said in the node log.
   */
  /** How long to wait before the next try of the catch-up read after this try (1, 2, ...) was refused for want of memory; null: no more tries. */
  static Duration catchUpWait(int attempt) {
    return attempt < CATCH_UP_TRIES ? Duration.ofSeconds(5L * attempt * attempt) : null;
  }

  private void catchUp(Session s, int attempt) {
    TriggerHost<Config> h = host;
    Matcher m = matcher;
    JsonNode all;
    boolean holding = canHold; // while the node holds its own working memory the read never waits for more
    try (Api api = Api.of(h, h.config().instance(), 1)) {
      all = api.get("/api/states", holding);
    } catch (Overloaded busy) {
      Duration wait = catchUpWait(attempt);
      if (wait != null && stillCurrent(s)) {
        try {
          Thread.sleep(wait);
        } catch (InterruptedException stopping) {
          Thread.currentThread().interrupt();
          return;
        }
        if (stillCurrent(s)) {
          catchUp(s, attempt + 1);
        }
        return;
      }
      h.log().warn("Could not read the current states after reconnecting (the server has no working memory for them: "
          + Why.of(busy) + "; tried " + attempt + " times), so changes during the gap may be missing");
      return;
    } catch (com.modcron.node.NodeError e) {
      h.log().warn("Could not read the current states after reconnecting, so changes during the gap may be missing: " + Why.of(e));
      return;
    }
    int sent = 0;
    int over = 0;
    for (JsonNode st : all) {
      if (!stillCurrent(s)) {
        return;
      }
      String id = st.path("entity_id").asString("");
      if (id.isEmpty() || !m.entities.matches(id)) {
        continue;
      }
      if (m.from != null) {
        continue; // what it was before the gap is not known
      }
      if (m.to != null && !m.to.equals(st.path("state").asString(null))) {
        continue;
      }
      boolean equal = true;
      for (Map.Entry<String, String> e : m.attributesEqual.entrySet()) {
        equal &= text(st.path("attributes").get(e.getKey())).equals(e.getValue() == null ? "" : e.getValue());
      }
      if (!equal || (!m.entities.any() && !limiter.knows(id))) {
        continue;
      }
      String stamp = st.path("last_updated").asString("");
      if (stamp.isEmpty()) {
        continue;
      }
      if (sent >= CATCH_UP_MAX) {
        if (!stamp.isEmpty() && limiter.differs(id, stamp)) {
          over++;
        }
        continue;
      }
      ObjectNode frame = Support.F.objectNode();
      frame.put("catchUp", true);
      ObjectNode ev = frame.putObject("event");
      ev.put("event_type", "state_changed").put("origin", "").put("time_fired", stamp);
      ObjectNode d = ev.putObject("data");
      d.put("entity_id", id).putNull("old_state");
      d.set("new_state", st);
      switch (limiter.offer(id, stamp, h.now().toEpochMilli(), frame.toString(), canHold)) {
        case SEND -> {
          sent++;
          send(ev, 0, true);
        }
        case HELD -> sent++;
        default -> {}
      }
    }
    h.log().info("After reconnecting, " + Support.count(sent, "state") + " that changed during the gap "
        + (sent == 1 ? "was" : "were") + " sent with catchUp: true (several changes in the gap are one, the latest)");
    if (over > 0) {
      h.log().warn(Support.count(over, "more entity") .replace("entitys", "entities") + " changed during the gap but are not sent: a catch-up sends at most " + CATCH_UP_MAX);
    }
  }

  // ----------------------------------------------------------------- what arrives

  /** The filters of a config, read once. */
  private static final class Matcher {
    final boolean states;
    final Glob entities;
    final boolean attributesToo;
    final Set<String> attributes;
    final String from;
    final String to;
    final Map<String, String> attributesEqual;
    final String eventType;
    final Map<String, String> eventData;

    Matcher(Config c) {
      states = listenFor(c).equals(STATE_CHANGES);
      entities = Glob.of(c.entities());
      attributesToo = STATE_OR_ATTRIBUTES.equals(c.sendWhen());
      attributes = new java.util.HashSet<>();
      if (c.attributes() != null) {
        c.attributes().stream().filter(a -> !Support.blank(a)).forEach(a -> attributes.add(a.strip()));
      }
      from = Support.blank(c.fromState()) ? null : c.fromState().strip();
      to = Support.blank(c.toState()) ? null : c.toState().strip();
      attributesEqual = c.attributesEqual() == null ? Map.of() : c.attributesEqual();
      eventType = Support.blank(c.eventType()) ? "" : c.eventType().strip();
      eventData = c.eventData() == null ? Map.of() : c.eventData();
    }
  }

  private void event(JsonNode event, String frame) {
    Matcher m = matcher;
    String type = event.path("event_type").asString("");
    if (m.states) {
      if (!type.equals("state_changed")) {
        return;
      }
      stateChange(m, event, frame);
    } else {
      if (!type.equals(m.eventType)) {
        return;
      }
      busEvent(m, event, frame);
    }
  }

  private void stateChange(Matcher m, JsonNode event, String frame) {
    JsonNode data = event.path("data");
    String id = data.path("entity_id").asString("");
    if (id.isEmpty() || !m.entities.matches(id)) {
      return;
    }
    JsonNode now = data.path("new_state");
    JsonNode before = data.path("old_state");
    String newState = now.isObject() ? now.path("state").asString(null) : null;
    String oldState = before.isObject() ? before.path("state").asString(null) : null;
    boolean stateChanged = !Objects.equals(newState, oldState);
    if (!stateChanged) {
      if (!m.attributesToo || !now.isObject() || !before.isObject()) {
        return;
      }
      if (!attributesChanged(m, before.path("attributes"), now.path("attributes"))) {
        return;
      }
    }
    if (m.from != null && !m.from.equals(oldState)) {
      return;
    }
    if (m.to != null && !m.to.equals(newState)) {
      return;
    }
    for (Map.Entry<String, String> e : m.attributesEqual.entrySet()) {
      if (!now.isObject() || !text(now.path("attributes").get(e.getKey())).equals(e.getValue() == null ? "" : e.getValue())) {
        return;
      }
    }
    JsonNode stampNode = now.isObject() ? now : before;
    String stamp = stampNode.path("last_updated").asString("") + (now.isObject() ? "" : "|removed");
    if (stamp.startsWith("|")) {
      stamp = null; // Home Assistant gave no time: nothing to tell a repeat by
    }
    long ms = host.now().toEpochMilli();
    switch (limiter.offer(id, stamp, ms, frame, canHold)) {
      case SEND -> send(event, 0, false);
      case HELD -> {}
      case REPEAT -> repeats++;
      case DROPPED -> {
        long n = ++dropped;
        if (n <= LOGGED || n % 100 == 0) {
          host.log().warn("A state change of " + id + " was dropped: " + Limiter.MAX_HELD
              + " entities are already waiting out their rate limit, or no working memory is left to hold more ("
              + Support.count(n, "change") + " dropped since the trigger started)");
        }
      }
    }
  }

  private static boolean attributesChanged(Matcher m, JsonNode before, JsonNode now) {
    Set<String> names = new java.util.TreeSet<>();
    before.propertyNames().forEach(names::add);
    now.propertyNames().forEach(names::add);
    for (String n : names) {
      if (!m.attributes.isEmpty() && !m.attributes.contains(n)) {
        continue;
      }
      if (!Objects.equals(before.get(n), now.get(n))) {
        return true;
      }
    }
    return false;
  }

  private static String text(JsonNode v) {
    if (v == null || v.isNull() || v.isMissingNode()) {
      return "\u0000missing";
    }
    return v.isString() ? v.asString() : v.toString();
  }

  private void busEvent(Matcher m, JsonNode event, String frame) {
    JsonNode data = event.path("data");
    for (Map.Entry<String, String> e : m.eventData.entrySet()) {
      if (!text(data.get(e.getKey())).equals(e.getValue() == null ? "" : e.getValue())) {
        return;
      }
    }
    String key = event.path("time_fired").asString("") + "|" + event.path("context").path("id").asString("") + "|" + frame.length() + "|" + frame.hashCode();
    synchronized (recentEvents) {
      if (!recentEvents.add(key)) {
        repeats++;
        return;
      }
      if (recentEvents.size() > RECENT_EVENTS) {
        var it = recentEvents.iterator();
        it.next();
        it.remove();
      }
    }
    ObjectNode p = Support.F.objectNode();
    p.put("kind", "event");
    p.put("eventType", event.path("event_type").asString(""));
    p.set("data", data.isMissingNode() ? Support.F.objectNode() : data);
    p.put("origin", event.path("origin").asString(""));
    p.put("firedAt", event.path("time_fired").asString(""));
    p.set("context", context(event.path("context")));
    emit(p);
  }

  /** The Modcron message of a state change; {@code merged} earlier changes were folded into it. */
  private void send(JsonNode event, int merged, boolean catchUp) {
    JsonNode data = event.path("data");
    JsonNode now = data.path("new_state");
    JsonNode before = data.path("old_state");
    String id = data.path("entity_id").asString("");
    ObjectNode p = Support.F.objectNode();
    p.put("kind", "state_changed");
    p.put("entityId", id);
    int dot = id.indexOf('.');
    p.put("domain", dot > 0 ? id.substring(0, dot) : "");
    p.put("state", now.isObject() ? now.path("state").asString(null) : null);
    p.put("previousState", before.isObject() ? before.path("state").asString(null) : null);
    JsonNode attrs = now.isObject() ? now.path("attributes") : Support.F.objectNode();
    p.set("attributes", attrs.isObject() ? attrs : Support.F.objectNode());
    ObjectNode changed = p.putObject("changedAttributes");
    JsonNode was = before.isObject() ? before.path("attributes") : Support.F.objectNode();
    Set<String> names = new java.util.TreeSet<>();
    was.propertyNames().forEach(names::add);
    attrs.propertyNames().forEach(names::add);
    for (String n : names) {
      if (!Objects.equals(was.get(n), attrs.get(n))) {
        ObjectNode c = changed.putObject(n);
        c.set("from", was.has(n) ? was.get(n) : Support.F.nullNode());
        c.set("to", attrs.has(n) ? attrs.get(n) : Support.F.nullNode());
      }
    }
    JsonNode basis = now.isObject() ? now : before;
    p.put("lastChanged", basis.path("last_changed").asString(""));
    p.put("lastUpdated", basis.path("last_updated").asString(""));
    p.put("firedAt", event.path("time_fired").asString(""));
    p.put("origin", event.path("origin").asString(""));
    p.set("context", context(now.isObject() ? now.path("context") : event.path("context")));
    p.put("coalesced", merged);
    if (!now.isObject()) {
      p.put("removed", true);
    }
    if (!before.isObject() && !catchUp) {
      p.put("added", true);
    }
    if (catchUp) {
      p.put("catchUp", true);
    }
    if (!emit(p)) {
      limiter.refused(id); // the flow did not take it: it is not sent, nor saved as sent
    }
  }

  private static ObjectNode context(JsonNode c) {
    ObjectNode o = Support.F.objectNode();
    o.put("id", c.path("id").asString(null));
    o.put("userId", c.path("user_id").asString(null));
    o.put("parentId", c.path("parent_id").asString(null));
    return o;
  }

  // ----------------------------------------------------------------- the flow

  /** Whether the flow took the message. */
  private boolean emit(ObjectNode payload) {
    TriggerHost<Config> h = host;
    try {
      h.emit("out", h.newMessage(payload));
      recovered();
      return true;
    } catch (Overloaded e) {
      busy.note(h.log(), e);
      dropped(h);
    } catch (TriggerDisabled e) {
      // a disabled trigger refuses: the message is dropped
    }
    return false;
  }

  private void dropped(TriggerHost<Config> h) {
    String text;
    synchronized (busyLock) {
      Instant now = h.now();
      busyDropped++;
      if (busySince == null) {
        busySince = now;
      }
      if (alarmUp) {
        return; // not connected: that alarm wins (read without the lock: see the order of locks)
      }
      if (busyUp && Duration.between(busyAlarmAt, now).compareTo(BUSY_ALARM_EVERY) < 0) {
        return;
      }
      busyUp = true;
      busyAlarmAt = now;
      text =
          "the flow is backed up: "
              + busyDropped
              + (busyDropped == 1 ? " message" : " messages")
              + " from Home Assistant dropped since "
              + java.time.format.DateTimeFormatter.ofPattern("HH:mm").withZone(java.time.ZoneOffset.UTC).format(busySince)
              + " UTC";
    }
    try {
      h.alarm(text);
    } catch (TriggerDisabled e) {
      // a stale host refuses alarms
    }
  }

  private void recovered() {
    boolean was;
    synchronized (busyLock) {
      was = busyUp;
      busyUp = false;
      busyDropped = 0;
      busySince = null;
      busyAlarmAt = null;
    }
    if (was) {
      synchronized (lock) {
        if (!alarmUp) {
          clearAlarm();
        }
      }
    }
  }

  private void clearAlarmIfNotBusy() {
    boolean b;
    synchronized (busyLock) {
      b = busyUp;
    }
    if (!b) {
      clearAlarm();
    }
  }
}

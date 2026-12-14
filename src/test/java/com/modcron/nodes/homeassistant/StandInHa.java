// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * A stand-in Home Assistant on 127.0.0.1, one port for both its APIs, following Home Assistant's
 * documented messages: the WebSocket API (auth_required, auth, auth_ok or auth_invalid,
 * subscribe_events, result, event, ping and pong) and the REST API (GET /api/states, GET
 * /api/states/&lt;id&gt;, POST /api/services/&lt;domain&gt;/&lt;service&gt;, POST /api/events/&lt;type&gt;, POST
 * /api/template), signed in with "Authorization: Bearer". Real Home Assistant is never used.
 *
 * <p>It can be told to misbehave as a remote server does: drop every WebSocket connection, go silent
 * (read and answer nothing), refuse the access token, refuse to be connected to, or drop a REST
 * connection after reading the request.
 */
final class StandInHa implements AutoCloseable {
  static final JsonMapper JSON = JsonMapper.builder().build();
  static final JsonNodeFactory F = JsonNodeFactory.instance;
  static final String TOKEN = "stand-in-token-0123456789";

  /** A REST request as the stand-in saw it. */
  record Seen(String method, String path, String body, String authorization) {}

  /** One WebSocket connection. */
  final class Ws {
    final Socket socket;
    volatile boolean signedIn;
    volatile int subscription = -1;
    volatile String subscribedTo;
    volatile boolean silent;
    final List<String> received = new CopyOnWriteArrayList<>();

    Ws(Socket socket) {
      this.socket = socket;
    }

    synchronized void send(String text) {
      try {
        byte[] p = text.getBytes(StandardCharsets.UTF_8);
        OutputStream o = socket.getOutputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        b.write(0x81);
        if (p.length < 126) {
          b.write(p.length);
        } else if (p.length < 65536) {
          b.write(126);
          b.write(p.length >> 8);
          b.write(p.length & 255);
        } else {
          b.write(127);
          for (int i = 7; i >= 0; i--) {
            b.write((int) ((long) p.length >> (8 * i)) & 255);
          }
        }
        b.write(p);
        o.write(b.toByteArray());
        o.flush();
      } catch (IOException e) {
        // the client is gone
      }
    }

    void close() {
      try {
        socket.close();
      } catch (IOException e) {
        // already
      }
    }
  }

  private final ServerSocket server;
  private final Thread acceptor;
  final List<Ws> allWs = new CopyOnWriteArrayList<>();
  final List<Seen> seen = new CopyOnWriteArrayList<>();
  final Map<String, ObjectNode> states = new LinkedHashMap<>();
  final AtomicInteger connectionsMade = new AtomicInteger();

  volatile String token = TOKEN;
  volatile boolean refuseConnections;
  volatile boolean silentNewConnections;
  volatile boolean dropRestAfterReading;
  volatile boolean subscribeFails;
  /** When above 0, GET /api/states answers a made-up array of about this many bytes, as it is read. */
  volatile long statesBytes;
  volatile String version = "2026.12.0";
  volatile boolean closed;

  StandInHa() throws IOException {
    server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    acceptor = Thread.ofPlatform().daemon().name("stand-in-ha").start(this::accept);
  }

  String url() {
    return "http://127.0.0.1:" + server.getLocalPort();
  }

  // ------------------------------------------------------------------ what a test can do

  /** The open WebSocket connections that have subscribed. */
  List<Ws> subscribed() {
    return allWs.stream().filter(w -> w.subscription >= 0 && !w.socket.isClosed()).toList();
  }

  /** Drops every WebSocket connection, as a restart of Home Assistant does. */
  void dropWebSockets() {
    for (Ws w : allWs) {
      w.close();
    }
  }

  /** Sends an event to every connection subscribed to its type (or to state_changed). */
  void publish(JsonNode event) {
    for (Ws w : allWs) {
      if (w.subscription >= 0 && !w.silent && event.path("event_type").asString().equals(w.subscribedTo)) {
        ObjectNode m = F.objectNode();
        m.put("id", w.subscription).put("type", "event");
        m.set("event", event);
        w.send(m.toString());
      }
    }
  }

  /** Sends the text as it is, to every subscribed connection. */
  void publishRaw(String text) {
    for (Ws w : allWs) {
      if (w.subscription >= 0 && !w.silent) {
        w.send(text);
      }
    }
  }

  static ObjectNode stateObject(String id, String state, Map<String, ?> attributes, String updated) {
    ObjectNode s = F.objectNode();
    s.put("entity_id", id).put("state", state);
    ObjectNode a = s.putObject("attributes");
    attributes.forEach((k, v) -> a.set(k, JSON.valueToTree(v)));
    s.put("last_changed", updated).put("last_updated", updated);
    s.putObject("context").put("id", "ctx-" + updated).putNull("parent_id").putNull("user_id");
    return s;
  }

  /** A state_changed event. */
  static ObjectNode stateChanged(ObjectNode oldState, ObjectNode newState) {
    ObjectNode e = F.objectNode();
    e.put("event_type", "state_changed");
    ObjectNode d = e.putObject("data");
    String id = (newState != null ? newState : oldState).path("entity_id").asString();
    d.put("entity_id", id);
    d.set("old_state", oldState == null ? F.nullNode() : oldState);
    d.set("new_state", newState == null ? F.nullNode() : newState);
    e.put("origin", "LOCAL");
    e.put("time_fired", newState != null ? newState.path("last_updated").asString() : "2026-12-09T10:00:00+00:00");
    e.putObject("context").put("id", "ctx-" + e.path("time_fired").asString()).putNull("parent_id").putNull("user_id");
    return e;
  }

  static ObjectNode busEvent(String type, Map<String, ?> data, String firedAt) {
    ObjectNode e = F.objectNode();
    e.put("event_type", type);
    ObjectNode d = e.putObject("data");
    data.forEach((k, v) -> d.set(k, JSON.valueToTree(v)));
    e.put("origin", "LOCAL").put("time_fired", firedAt);
    e.putObject("context").put("id", "ctx-" + firedAt).putNull("parent_id").putNull("user_id");
    return e;
  }

  void state(String id, String state, Map<String, ?> attributes) {
    synchronized (states) {
      states.put(id, stateObject(id, state, attributes, "2026-12-09T09:00:00+00:00"));
    }
  }

  List<Seen> rest(String method, String pathStart) {
    return seen.stream().filter(s -> s.method().equals(method) && s.path().startsWith(pathStart)).toList();
  }

  // ------------------------------------------------------------------ the server

  private void accept() {
    while (!closed) {
      try {
        Socket s = server.accept();
        connectionsMade.incrementAndGet();
        Thread.ofVirtual().start(() -> serve(s));
      } catch (IOException e) {
        return;
      }
    }
  }

  private void serve(Socket s) {
    try {
      if (refuseConnections) {
        s.close();
        return;
      }
      InputStream in = s.getInputStream();
      String head = readHead(in);
      if (head == null) {
        s.close();
        return;
      }
      String[] lines = head.split("\r\n");
      String[] req = lines[0].split(" ");
      Map<String, String> h = new LinkedHashMap<>();
      for (int i = 1; i < lines.length; i++) {
        int c = lines[i].indexOf(':');
        if (c > 0) {
          h.put(lines[i].substring(0, c).trim().toLowerCase(), lines[i].substring(c + 1).trim());
        }
      }
      if ("websocket".equalsIgnoreCase(h.get("upgrade"))) {
        webSocket(s, req[1], h);
      } else {
        rest(s, req[0], req[1], h);
      }
    } catch (IOException e) {
      // the client went
    } finally {
      try {
        s.close();
      } catch (IOException e) {
        // already
      }
    }
  }

  private static String readHead(InputStream in) throws IOException {
    ByteArrayOutputStream b = new ByteArrayOutputStream();
    int last4 = 0;
    int c;
    while ((c = in.read()) >= 0) {
      b.write(c);
      last4 = (last4 << 8) | c;
      if (last4 == 0x0d0a0d0a) {
        return b.toString(StandardCharsets.ISO_8859_1).replace("\r\n\r\n", "");
      }
      if (b.size() > 16384) {
        return null;
      }
    }
    return null;
  }

  // ------------------------------------------------------------------ WebSocket

  private void webSocket(Socket s, String path, Map<String, String> h) throws IOException {
    if (!path.endsWith("/api/websocket")) {
      s.getOutputStream().write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".getBytes());
      return;
    }
    try {
      String accept =
          Base64.getEncoder()
              .encodeToString(
                  MessageDigest.getInstance("SHA-1")
                      .digest((h.get("sec-websocket-key") + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.ISO_8859_1)));
      s.getOutputStream()
          .write(
              ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: "
                      + accept
                      + "\r\n\r\n")
                  .getBytes(StandardCharsets.ISO_8859_1));
      s.getOutputStream().flush();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
    Ws ws = new Ws(s);
    ws.silent = silentNewConnections;
    allWs.add(ws);
    if (!ws.silent) {
      ws.send("{\"type\":\"auth_required\",\"ha_version\":\"" + version + "\"}");
    }
    InputStream in = s.getInputStream();
    while (true) {
      String text = readFrame(in, ws);
      if (text == null) {
        return;
      }
      ws.received.add(text);
      if (ws.silent) {
        continue;
      }
      JsonNode m = JSON.readTree(text);
      switch (m.path("type").asString("")) {
        case "auth" -> {
          if (m.path("access_token").asString("").equals(token)) {
            ws.signedIn = true;
            ws.send("{\"type\":\"auth_ok\",\"ha_version\":\"" + version + "\"}");
          } else {
            ws.send("{\"type\":\"auth_invalid\",\"message\":\"Invalid access token or password\"}");
            return;
          }
        }
        case "subscribe_events" -> {
          int id = m.path("id").asInt();
          if (!ws.signedIn) {
            return;
          }
          if (subscribeFails) {
            ws.send("{\"id\":" + id + ",\"type\":\"result\",\"success\":false,\"error\":{\"code\":\"unauthorized\",\"message\":\"Unauthorized\"}}");
          } else {
            ws.subscribedTo = m.path("event_type").asString();
            ws.subscription = id;
            ws.send("{\"id\":" + id + ",\"type\":\"result\",\"success\":true,\"result\":null}");
          }
        }
        case "ping" -> ws.send("{\"id\":" + m.path("id").asInt() + ",\"type\":\"pong\"}");
        default -> {}
      }
    }
  }

  /** The most a frame from the node under test may carry: no test sends more. */
  private static final long MOST_FRAME_BYTES = 1L << 20;

  /** Reads one frame from a client (masked); returns its text, null at a close. */
  private static String readFrame(InputStream in, Ws ws) throws IOException {
    while (true) {
      int b0 = in.read();
      if (b0 < 0) {
        return null;
      }
      int b1 = in.read();
      if (b1 < 0) {
        return null;
      }
      int opcode = b0 & 0x0f;
      long len = b1 & 0x7f;
      if (len == 126) {
        int hi = in.read();
        int lo = in.read();
        if (hi < 0 || lo < 0) {
          return null;
        }
        len = (hi << 8) | lo;
      } else if (len == 127) {
        len = 0;
        for (int i = 0; i < 8 && len >= 0; i++) {
          int next = in.read();
          len = next < 0 ? -1 : (len << 8) | next;
        }
      }
      if (len < 0 || len > MOST_FRAME_BYTES) {
        return null; // the stream ended inside the header, or a length no test sends
      }
      byte[] mask = new byte[4];
      boolean masked = (b1 & 0x80) != 0;
      if (masked) {
        in.readNBytes(mask, 0, 4);
      }
      byte[] p = in.readNBytes((int) len);
      if (masked) {
        for (int i = 0; i < p.length; i++) {
          p[i] ^= mask[i % 4];
        }
      }
      if (opcode == 8) {
        return null;
      }
      if (opcode == 9) {
        // a ping: the JDK client may send one; a silent server answers nothing
        if (!ws.silent) {
          synchronized (ws) {
            ws.socket.getOutputStream().write(new byte[] {(byte) 0x8a, 0});
            ws.socket.getOutputStream().flush();
          }
        }
        continue;
      }
      if (opcode == 1) {
        return new String(p, StandardCharsets.UTF_8);
      }
    }
  }

  // ------------------------------------------------------------------ REST

  private void rest(Socket s, String method, String target, Map<String, String> h) throws IOException {
    int length = h.containsKey("content-length") ? Integer.parseInt(h.get("content-length")) : 0;
    String body = new String(s.getInputStream().readNBytes(length), StandardCharsets.UTF_8);
    seen.add(new Seen(method, target, body, h.get("authorization")));
    if (dropRestAfterReading) {
      s.close();
      return;
    }
    String path = target.contains("?") ? target.substring(0, target.indexOf('?')) : target;
    String query = target.contains("?") ? target.substring(target.indexOf('?') + 1) : "";
    int status = 200;
    String type = "application/json";
    String out;
    if (!("Bearer " + token).equals(h.get("authorization"))) {
      status = 401;
      type = "text/plain";
      out = "401: Unauthorized";
    } else if (path.equals("/api/states") && method.equals("GET") && statesBytes > 0) {
      bigStates(s);
      return;
    } else if (path.equals("/api/states") && method.equals("GET")) {
      ArrayNode a = F.arrayNode();
      synchronized (states) {
        states.values().forEach(a::add);
      }
      out = a.toString();
    } else if (path.startsWith("/api/states/") && method.equals("GET")) {
      ObjectNode st;
      synchronized (states) {
        st = states.get(path.substring("/api/states/".length()));
      }
      if (st == null) {
        status = 404;
        out = "{\"message\":\"Entity not found.\"}";
      } else {
        out = st.toString();
      }
    } else if (path.startsWith("/api/services/") && method.equals("POST")) {
      String[] p = path.substring("/api/services/".length()).split("/");
      JsonNode b = body.isBlank() ? F.objectNode() : JSON.readTree(body);
      if (p.length != 2 || p[0].equals("nowhere")) {
        status = 404;
        out = "{\"message\":\"Service not found.\"}";
      } else if (p[0].equals("garbled")) {
        type = "text/plain";
        out = "done";
      } else if (query.contains("return_response")) {
        out = "{\"changed_states\":[],\"service_response\":{\"forecast\":[{\"temperature\":7}],\"called\":\"" + p[0] + "." + p[1] + "\"}}";
      } else {
        ArrayNode changed = F.arrayNode();
        JsonNode ids = b.path("entity_id");
        for (JsonNode id : ids.isArray() ? ids : F.arrayNode()) {
          changed.add(stateObject(id.asString(), "on", Map.of(), "2026-12-09T10:00:00+00:00"));
        }
        out = changed.toString();
      }
    } else if (path.startsWith("/api/events/") && method.equals("POST")) {
      out = "{\"message\":\"Event " + path.substring("/api/events/".length()) + " fired.\"}";
    } else if (path.equals("/api/template") && method.equals("POST")) {
      JsonNode b = JSON.readTree(body);
      String t = b.path("template").asString("");
      type = "text/plain";
      if (t.contains("boom")) {
        status = 400;
        out = "TemplateSyntaxError: unexpected 'boom'";
      } else if (t.contains("tojson")) {
        out = "[1, 2, 3]";
      } else {
        out = "rendered: " + t + " with " + b.path("variables");
      }
    } else {
      status = 404;
      out = "{\"message\":\"Not found.\"}";
    }
    byte[] bytes = out.getBytes(StandardCharsets.UTF_8);
    s.getOutputStream()
        .write(
            ("HTTP/1.1 " + status + " X\r\nContent-Type: " + type + "\r\nContent-Length: " + bytes.length + "\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
    s.getOutputStream().write(bytes);
    s.getOutputStream().flush();
  }

  /** Streams about {@link #statesBytes} bytes of states (about 1 KB each), never holding them. */
  private void bigStates(Socket s) throws IOException {
    String filler = "x".repeat(700);
    String one = "{\"entity_id\":\"sensor.e%07d\",\"state\":\"1\",\"attributes\":{\"note\":\"" + filler + "\"},"
        + "\"last_changed\":\"2026-12-09T09:00:00+00:00\",\"last_updated\":\"2026-12-09T09:00:00+00:00\","
        + "\"context\":{\"id\":\"c\",\"parent_id\":null,\"user_id\":null}}";
    int each = String.format(one, 0).length();
    long n = Math.max(1, statesBytes / (each + 1));
    long total = 2 + n * each + (n - 1);
    OutputStream o = s.getOutputStream();
    o.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + total + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
    o.write('[');
    for (long i = 0; i < n; i++) {
      if (i > 0) {
        o.write(',');
      }
      o.write(String.format(one, i).getBytes(StandardCharsets.ISO_8859_1));
    }
    o.write(']');
    o.flush();
  }

  @Override
  public void close() {
    closed = true;
    try {
      server.close();
    } catch (IOException e) {
      // already
    }
    dropWebSockets();
  }
}

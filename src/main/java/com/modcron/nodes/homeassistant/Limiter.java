// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What Home Assistant In keeps about the entities it hears, in bounds that do not depend on how
 * many entities a Home Assistant has or how fast they change:
 *
 * <ul>
 *   <li><b>The rate limit.</b> An entity is sent at most once in a window. A change inside the
 *       window is held, and a later one replaces it (the entity's latest state is what matters), so
 *       when the window ends the latest is sent, once, and says how many were merged into it. The
 *       first change after a quiet while is sent at once.
 *   <li><b>No repeats.</b> Each entity remembers the stamp of the last change accepted; the same
 *       stamp again (a replay after a reconnect, a proxy sending a frame twice) is a repeat.
 * </ul>
 *
 * Bounds: at most {@link #MAX_ENTITIES} entities are remembered (the least recently heard are
 * forgotten, which only means their next change is sent at once, as for an entity quiet for the
 * window), and at most {@link #MAX_HELD}
 * changes, {@link #MAX_HELD_CHARS} characters in all, are held; a change that finds no room is
 * refused ({@link Verdict#DROPPED}) and counted by the caller. All times are milliseconds from any
 * fixed start.
 */
final class Limiter {
  static final int MAX_ENTITIES = 15_000;
  static final int MAX_HELD = 1_000;
  static final int MAX_HELD_CHARS = 512 * 1024;

  enum Verdict {
    /** Send it now. */
    SEND,
    /** Held: it is sent when the entity's window ends. */
    HELD,
    /** The entity's last change had this very stamp. */
    REPEAT,
    /** Held changes are at their bounds: not sent, not held. */
    DROPPED
  }

  /** FNV-1a over the characters, in 64 bits. */
  static long hash(String s) {
    long h = 0xcbf29ce484222325L;
    for (int i = 0; i < s.length(); i++) {
      h ^= s.charAt(i);
      h *= 0x100000001b3L;
    }
    return h;
  }

  /** A held change whose window has ended. */
  record Due(String entity, String frame, int merged) {}

  private static final class Slot {
    long last = Long.MIN_VALUE / 2;
    long stamp; // a hash of the last change's stamp: 64 bits, so no two real stamps are taken for one
    boolean stamped;
    long sent; // the stamp of the last change SENT (not merely held): what a restart may rely on
    boolean wasSent;
    long before; // what sent and wasSent were before the last send, for a send the flow refused
    boolean wasSentBefore;
    String held;
    int merged;
  }

  private final long window;
  private final int maxEntities;
  private final int maxHeld;
  private final int maxHeldChars;
  private final Map<String, Slot> slots = new LinkedHashMap<>(256, 0.75f, true);
  private final Map<String, Slot> held = new LinkedHashMap<>();
  private long heldChars;

  Limiter(long windowMillis) {
    this(windowMillis, MAX_ENTITIES, MAX_HELD, MAX_HELD_CHARS);
  }

  Limiter(long windowMillis, int maxEntities, int maxHeld, int maxHeldChars) {
    this.window = Math.max(0, windowMillis);
    this.maxEntities = maxEntities;
    this.maxHeld = maxHeld;
    this.maxHeldChars = maxHeldChars;
  }

  /**
   * What to do with a change.
   *
   * @param stamp what identifies this change of the entity (its last_updated), or null for none
   * @param frame what is kept if the change is held (parsed again when it is sent)
   * @param canHold false when nothing may be held (no working memory was given for it)
   */
  synchronized Verdict offer(String entity, String stamp, long now, String frame, boolean canHold) {
    Slot s = slots.get(entity);
    if (s == null) {
      s = new Slot();
      slots.put(entity, s);
      forgetOldest();
    }
    long h = stamp == null ? 0 : hash(stamp);
    if (stamp != null && s.stamped && h == s.stamp) {
      return Verdict.REPEAT;
    }
    if (window == 0 || (s.held == null && now - s.last >= window)) {
      s.stamp = h;
      s.stamped = stamp != null;
      s.before = s.sent;
      s.wasSentBefore = s.wasSent;
      s.sent = h;
      s.wasSent = stamp != null;
      s.last = now;
      version++;
      return Verdict.SEND;
    }
    int len = frame.length();
    if (s.held != null) {
      heldChars += len - s.held.length();
      s.held = frame;
      s.merged++;
      s.stamp = h;
      s.stamped = stamp != null;
      return Verdict.HELD;
    }
    if (!canHold || held.size() >= maxHeld || heldChars + len > maxHeldChars) {
      return Verdict.DROPPED;
    }
    s.stamp = h;
    s.stamped = stamp != null;
    s.held = frame;
    s.merged = 0;
    heldChars += len;
    held.put(entity, s);
    return Verdict.HELD;
  }

  /** The held changes whose window has ended; they count as sent now. */
  synchronized List<Due> due(long now) {
    if (held.isEmpty()) {
      return List.of();
    }
    List<Due> out = null;
    for (Iterator<Map.Entry<String, Slot>> it = held.entrySet().iterator(); it.hasNext(); ) {
      Map.Entry<String, Slot> e = it.next();
      Slot s = e.getValue();
      if (now - s.last >= window) {
        if (out == null) {
          out = new ArrayList<>();
        }
        out.add(new Due(e.getKey(), s.held, s.merged));
        heldChars -= s.held.length();
        s.held = null;
        s.merged = 0;
        s.last = now;
        s.before = s.sent;
        s.wasSentBefore = s.wasSent;
        s.sent = s.stamp;
        s.wasSent = s.stamped;
        version++;
        it.remove();
      }
    }
    return out == null ? List.of() : out;
  }

  /** Forgets what is held and remembered. */
  synchronized void clear() {
    slots.clear();
    held.clear();
    heldChars = 0;
  }

  /** Counts the changes accepted, so a save can tell whether anything is new. */
  private long version;
  private long savedVersion;

  /** Whether a change was accepted since the last {@link #snapshot}. */
  synchronized boolean changed() {
    return version != savedVersion;
  }

  /**
   * The stamps of the last change SENT of the most recently heard entities, up to {@code most},
   * oldest first, for saving (a change that is only held is not sent, and is lost at a stop, so
   * it must not be saved as sent: the catch-up after the restart sends it);
   * from now on {@link #changed} is false until another change is accepted.
   */
  synchronized java.util.LinkedHashMap<String, Long> snapshot(int most) {
    savedVersion = version;
    java.util.LinkedHashMap<String, Long> all = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, Slot> e : slots.entrySet()) {
      if (e.getValue().wasSent) {
        all.put(e.getKey(), e.getValue().sent);
      }
    }
    int skip = Math.max(0, all.size() - most);
    java.util.LinkedHashMap<String, Long> out = new java.util.LinkedHashMap<>();
    for (Map.Entry<String, Long> e : all.entrySet()) {
      if (skip-- > 0) {
        continue;
      }
      out.put(e.getKey(), e.getValue());
    }
    return out;
  }

  /** Remembers what an earlier run saved: this entity's last change had a stamp of this hash. */
  synchronized void restore(String entity, long stampHash) {
    Slot s = new Slot();
    s.stamp = stampHash;
    s.stamped = true;
    s.sent = stampHash;
    s.wasSent = true;
    slots.put(entity, s);
    forgetOldest();
  }

  /**
   * The flow refused the change just sent for this entity: it is not sent after all. The entity
   * goes back to what was last sent before it, so a later catch-up (or the same change again)
   * sends it, and a save never says it was sent.
   */
  synchronized void refused(String entity) {
    Slot s = slots.get(entity);
    if (s == null) {
      return;
    }
    s.sent = s.before;
    s.wasSent = s.wasSentBefore;
    s.stamp = s.sent;
    s.stamped = s.wasSent;
    version++;
  }

  /** Whether the entity is remembered (a change of it was heard). */
  synchronized boolean knows(String entity) {
    return slots.containsKey(entity);
  }

  /** Whether the entity's last accepted change has another stamp than this one (or none). */
  synchronized boolean differs(String entity, String stamp) {
    Slot s = slots.get(entity);
    return s == null || !s.stamped || s.stamp != hash(stamp);
  }

  synchronized int entities() {
    return slots.size();
  }

  synchronized int heldCount() {
    return held.size();
  }

  synchronized long heldChars() {
    return heldChars;
  }

  /** Forgets the least recently heard entities that hold nothing, down to the bound. */
  private void forgetOldest() {
    if (slots.size() <= maxEntities) {
      return;
    }
    for (Iterator<Map.Entry<String, Slot>> it = slots.entrySet().iterator();
        it.hasNext() && slots.size() > maxEntities; ) {
      if (it.next().getValue().held == null) {
        it.remove();
      }
    }
  }
}

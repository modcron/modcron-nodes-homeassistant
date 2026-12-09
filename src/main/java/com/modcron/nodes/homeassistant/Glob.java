// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The entity ids a node means: whole ids, and patterns with {@code *} (any run of characters, also
 * none) and {@code ?} (one character), such as {@code light.*} or {@code sensor.*_power}. Matching
 * walks the id once and never backtracks more than a pattern has stars, so no pattern can make it
 * slow. No entry means every entity.
 */
final class Glob {
  private final Set<String> ids = new HashSet<>();
  private final List<String> patterns = new ArrayList<>();

  private Glob() {}

  /** A matcher for the entries, trimmed and in lower case (Home Assistant's ids are). */
  static Glob of(List<String> entries) {
    Glob g = new Glob();
    if (entries != null) {
      for (String e : entries) {
        if (e == null || e.isBlank()) {
          continue;
        }
        String s = e.strip().toLowerCase(Locale.ROOT);
        if (s.indexOf('*') >= 0 || s.indexOf('?') >= 0) {
          g.patterns.add(s);
        } else {
          g.ids.add(s);
        }
      }
    }
    return g;
  }

  /** Whether any entry was given. */
  boolean any() {
    return !ids.isEmpty() || !patterns.isEmpty();
  }

  boolean matches(String entityId) {
    if (!any()) {
      return true;
    }
    if (entityId == null) {
      return false;
    }
    if (ids.contains(entityId)) {
      return true;
    }
    for (String p : patterns) {
      if (match(p, entityId)) {
        return true;
      }
    }
    return false;
  }

  /** In words, what is wrong with an entry (an id or a pattern), or null. */
  static String problem(String entry) {
    String s = entry.strip();
    if (s.length() > 255) {
      return "is longer than an entity id can be (255 characters)";
    }
    if (!s.toLowerCase(Locale.ROOT).matches("[a-z0-9_*?]+\\.[a-z0-9_*?]+")) {
      return "is not an entity id (such as light.kitchen) or a pattern (such as light.* or"
          + " sensor.*_power): a domain, a dot, then a name, in lower case, with * for any run of"
          + " characters";
    }
    return null;
  }

  /** The classic iterative wildcard match. */
  static boolean match(String pattern, String text) {
    int p = 0;
    int t = 0;
    int star = -1;
    int mark = 0;
    while (t < text.length()) {
      if (p < pattern.length()
          && (pattern.charAt(p) == '?' || pattern.charAt(p) == text.charAt(t))) {
        p++;
        t++;
      } else if (p < pattern.length() && pattern.charAt(p) == '*') {
        star = p++;
        mark = t;
      } else if (star >= 0) {
        p = star + 1;
        t = ++mark;
      } else {
        return false;
      }
    }
    while (p < pattern.length() && pattern.charAt(p) == '*') {
      p++;
    }
    return p == pattern.length();
  }
}

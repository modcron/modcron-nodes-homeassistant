// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;
import java.net.URI;
import java.util.Locale;

/**
 * A Home Assistant server: its address and a long-lived access token. Every Home Assistant node
 * names one; nodes hold no token.
 */
@ServiceType(
    id = "home-assistant",
    name = "Home Assistant",
    description =
        "A Home Assistant server. The Home Assistant nodes read its state changes and events over"
            + " its WebSocket API and act on it through its REST API, signed in with a long-lived"
            + " access token made in Home Assistant (your profile, Security, Long-lived access"
            + " tokens). The token acts as the user who made it: make it for a user that may do"
            + " only what the flows need.",
    icon = "home")
public record HomeAssistantInstance(
    @Field(
            label = "Address",
            required = true,
            help =
                "Where Home Assistant is, such as http://homeassistant.local:8123 or"
                    + " https://ha.example.com. With a path if a proxy serves it under one. Put no"
                    + " token in it: it has its own field. The WebSocket address is made from it"
                    + " (ws:// or wss://, then /api/websocket).")
        String url,
    @Field(
            label = "Access token",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "A long-lived access token from your Home Assistant profile (Security, Long-lived"
                    + " access tokens, Create token). Kept in the server's encrypted secrets file; never shown"
                    + " again, never written to a log line, an error or a Modcron message. A new"
                    + " token is used from the next connection or message on, with no reset.")
        String token,
    @Field(
            label = "Don't check the server's certificate",
            kind = FieldKind.BOOLEAN,
            defaultValue = "false",
            help =
                "For an https:// address. Off (the default): the server's certificate must come"
                    + " from an authority this server trusts and name the host. On: it is not"
                    + " checked at all (self-signed, expired, any name), for a Home Assistant whose"
                    + " certificate cannot be put among the trusted ones. Anyone on the network"
                    + " path could then read or change what is sent, the token included. Use it"
                    + " only on a network you trust.")
        Boolean skipTlsChecks) {

  /** The base address of the REST API, without trailing slashes. */
  public String base() {
    return url == null ? "" : url.strip().replaceAll("/+$", "");
  }

  /** Whether the certificate is not checked. */
  public boolean unverified() {
    return Boolean.TRUE.equals(skipTlsChecks) && base().toLowerCase(Locale.ROOT).startsWith("https:");
  }

  /** In words, what is wrong with the address, or null. */
  public String addressProblem() {
    String b = base();
    if (b.isEmpty()) {
      return "The address of the Home Assistant service is empty";
    }
    URI u;
    try {
      u = new URI(b);
    } catch (java.net.URISyntaxException e) {
      return "The address of the Home Assistant service is not an address: " + e.getReason();
    }
    String s = u.getScheme() == null ? "" : u.getScheme().toLowerCase(Locale.ROOT);
    if (!(s.equals("http") || s.equals("https")) || u.getHost() == null) {
      return "The address of the Home Assistant service must start with http:// or https://";
    }
    if (u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) {
      return "The address of the Home Assistant service has no place for a user, a password, a"
          + " query or a #: the token has its own field";
    }
    return null;
  }

  /** The WebSocket address: ws:// or wss://, the address's path, then /api/websocket. */
  public URI webSocketAddress() {
    String b = base();
    String ws = b.regionMatches(true, 0, "https:", 0, 6) ? "wss:" + b.substring(6) : "ws:" + b.substring(5);
    return URI.create(ws + "/api/websocket");
  }

  /** Without the token: for anything printed. */
  @Override
  public String toString() {
    return "HomeAssistantInstance[url=" + base() + "]";
  }
}

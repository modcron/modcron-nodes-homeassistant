// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

/** Help texts the Home Assistant node types share. */
final class Help {
  private Help() {}

  static final String INSTANCE =
      "The Home Assistant to use. Create a Home Assistant service under Services: it holds the"
          + " address and the long-lived access token. Nodes hold no token.";

  static final String NOT_TRIED =
      " Not yet tried against a real Home Assistant: its tests run against a stand-in that follows"
          + " Home Assistant's documented messages.";
}

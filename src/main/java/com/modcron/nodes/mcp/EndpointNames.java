// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.DraftView;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

/**
 * The tool names the other nodes of an endpoint offer, for the draft check: a name offered twice on
 * one endpoint is refused before deploy, by both nodes. MCP Tool nodes offer their name; MCP Bridge
 * nodes their prefix and each ticked remote name.
 */
final class EndpointNames {
  private EndpointNames() {}

  /**
   * One problem in words for each of {@code mine} another node of the endpoint offers too. The
   * other node is named by its kind, and for one of another namespace not even that: a draft check
   * must not quote another namespace's nodes.
   */
  static List<String> clashes(String endpoint, List<String> mine, DraftView draft) {
    List<String> problems = new ArrayList<>();
    Set<String> tools = new LinkedHashSet<>();
    Set<String> bridged = new LinkedHashSet<>();
    for (JsonNode other : draft.otherConfigs("mcp-tool")) {
      if (endpoint.equals(other.path("endpoint").asString("").strip())) {
        tools.add(other.path("name").asString("").strip());
      }
    }
    for (JsonNode other : draft.otherConfigs("mcp-bridge")) {
      if (endpoint.equals(other.path("endpoint").asString("").strip())) {
        bridged.addAll(bridgeOffers(other));
      }
    }
    Set<String> elsewhere = new LinkedHashSet<>();
    for (JsonNode other : draft.serviceMembers()) elsewhere.addAll(offeredBy(other));
    for (String name : mine) {
      String by;
      if (bridged.contains(name)) by = "an MCP Bridge";
      else if (tools.contains(name)) by = "an MCP Tool";
      else if (elsewhere.contains(name)) by = "a node in another namespace";
      else continue;
      problems.add(twice(name, endpoint, by));
    }
    return problems;
  }

  /**
   * For an MCP Tool's name: a problem in words if an MCP Bridge of the endpoint offers it too (an
   * MCP Tool of the same name is the MCP Tool's own check).
   */
  static List<String> bridgeClashes(String endpoint, String name, DraftView draft) {
    for (JsonNode other : draft.otherConfigs("mcp-bridge")) {
      if (endpoint.equals(other.path("endpoint").asString("").strip()) && bridgeOffers(other).contains(name)) {
        return List.of(twice(name, endpoint, "an MCP Bridge"));
      }
    }
    for (JsonNode other : draft.serviceMembers()) {
      if (other.has(McpBridge.SHOWN_OFFERS) && offeredBy(other).contains(name)) {
        return List.of(twice(name, endpoint, "an MCP Bridge in another namespace"));
      }
    }
    return List.of();
  }

  private static String twice(String name, String endpoint, String by) {
    return "'" + name + "' is offered twice on the endpoint '" + endpoint + "': by this node and by " + by
        + ". Tool names are unique on an endpoint: give the bridge a name prefix, or rename the tool.";
  }

  /** What a member offers, from its shown fields: a bridge's offers, or an MCP Tool's name. */
  static List<String> offeredBy(JsonNode shown) {
    JsonNode offers = shown.get(McpBridge.SHOWN_OFFERS);
    if (offers != null && offers.isArray()) {
      List<String> names = new ArrayList<>();
      for (JsonNode n : offers) names.add(n.asString("").strip());
      return names;
    }
    return List.of(shown.path("name").asString("").strip());
  }

  /** What a bridge of this saved config offers: its prefix and each ticked name. */
  static List<String> bridgeOffers(JsonNode config) {
    String prefix = config.path("prefix").asString("").strip();
    List<String> names = new ArrayList<>();
    for (JsonNode t : config.path("tools")) {
      String name = t.asString("").strip();
      if (!name.isEmpty()) names.add(prefix + name);
    }
    return names;
  }
}

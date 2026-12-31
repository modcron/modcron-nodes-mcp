// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.Member;
import com.modcron.node.NodeError;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One tool of an MCP server that an MCP Bridge member offers on its endpoint: under the bridge's
 * prefix and its name on that server, with the MCP server's own description, schemas and hints, and its calls handed to
 * the bridge node.
 */
final class BridgedTool implements OfferedTool {
  /**
   * The parts of a tool's entry in the MCP server's list that are passed on unchanged; the name is the offered
   * one. Others (such as the server's own {@code _meta}, or what this endpoint does not do: task
   * support) are left out.
   */
  static final List<String> PASSED_ON = List.of("title", "description", "inputSchema", "outputSchema", "annotations", "icons");

  private final Member member;
  private final String name;
  private final String remoteName;
  private final String serverName;
  private final JsonNode remote;
  private final int waitSeconds;
  private final String unavailable;

  private BridgedTool(Member member, String name, String remoteName, String serverName, JsonNode remote, int waitSeconds, String unavailable) {
    this.member = member;
    this.name = name;
    this.remoteName = remoteName;
    this.serverName = serverName;
    this.remote = remote;
    this.waitSeconds = waitSeconds;
    this.unavailable = unavailable;
  }

  /**
   * The tools of one bridge member: each ticked name, offered when its last list has it; one its
   * server no longer lists, or a list not read yet, is not offered and says why.
   */
  static List<OfferedTool> of(Member member, JsonNode shown, BridgeTools.Listing listing) {
    String prefix = shown.path("prefix").asString("").strip();
    String server = shown.path("server").asString("").strip();
    int wait = shown.path("waitSeconds").isNumber() ? shown.get("waitSeconds").asInt() : McpBridge.DEFAULT_WAIT_SECONDS;
    List<OfferedTool> tools = new ArrayList<>();
    for (JsonNode t : shown.path("tools")) {
      String remoteName = t.asString("").strip();
      if (remoteName.isEmpty()) continue;
      BridgeTools.Remote r = listing.find(remoteName);
      String why = null;
      if (r == null) {
        why = listing.readAt() == null
            ? "The tools of the MCP server '" + server + "' have not been read yet, so '" + prefix + remoteName
                + "' did not run. Try again in a few minutes."
            : "The MCP server '" + server + "' no longer offers the tool '" + remoteName + "', so '" + prefix + remoteName
                + "' did not run. List the tools again.";
      }
      tools.add(new BridgedTool(member, prefix + remoteName, remoteName, server, r == null ? null : r.definition(), wait, why));
    }
    return tools;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public String nodeId() {
    return member.nodeId();
  }

  @Override
  public String nodeName() {
    return member.name();
  }

  @Override
  public boolean enabled() {
    return member.enabled();
  }

  @Override
  public String unavailable() {
    return unavailable;
  }

  @Override
  public ObjectNode definition() {
    ObjectNode t = Protocol.NODES.objectNode();
    t.put("name", name);
    for (String part : PASSED_ON) {
      JsonNode v = remote == null ? null : remote.get(part);
      if (v != null && !v.isNull()) t.set(part, v);
    }
    if (!t.has("inputSchema") || !t.get("inputSchema").isObject()) {
      t.putObject("inputSchema").put("type", "object"); // the protocol asks for one
    }
    return t;
  }

  @Override
  public List<String> check(JsonNode arguments) {
    return SchemaCheck.check(remote == null ? null : remote.get("inputSchema"), arguments);
  }

  @Override
  public int waitSeconds() {
    return waitSeconds;
  }

  @Override
  public String errorFlag() {
    return ToolResults.DEFAULT_ERROR_FLAG;
  }

  @Override
  public boolean errorRecordIsToolError() {
    return true;
  }

  /** The bridge gets the name on the MCP server, the name the agent called, and the arguments. */
  @Override
  public void call(JsonNode arguments, Duration deadline, HeldCaller caller) throws NodeError {
    ObjectNode request = Protocol.NODES.objectNode();
    request.put("tool", remoteName);
    request.put("name", name);
    request.put("server", serverName);
    request.set("arguments", arguments);
    member.serve(request, deadline, caller);
  }
}

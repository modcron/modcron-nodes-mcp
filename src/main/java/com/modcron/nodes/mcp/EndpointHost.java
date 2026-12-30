// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.Logger;
import com.modcron.node.NodeMemory;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * What a running MCP endpoint needs from the server: its settings, the tool nodes that name it, and
 * a way to hand a call to one of them. The plugin's own seam: the server's endpoint API is adapted
 * to it in one place, so the protocol code does not depend on how the server offers it.
 */
interface EndpointHost {
  /** The endpoint's settings, with its key. */
  McpEndpoint settings();

  /**
   * The MCP Tool nodes that name this endpoint and are deployed now, enabled or not, read at the
   * moment of the call (cheap: the server keeps the list).
   */
  List<ToolMember> members();

  /**
   * The remote tools the MCP Bridge nodes that name this endpoint offer, deployed now, enabled or
   * not, ticked tools that are gone from their server included (with {@link
   * OfferedTool#unavailable}), read at the moment of the call (cheap: the bridges keep their lists).
   */
  default List<OfferedTool> bridged() {
    return List.of();
  }

  Logger log();

  /**
   * Working memory for what the endpoint builds while it answers: a request's parsed body, a
   * result's JSON. Reserved before building, so a burst of large calls is refused in words, never
   * run out of memory.
   */
  NodeMemory memory();

  /** One deployed MCP Tool node of this endpoint. */
  interface ToolMember extends OfferedTool {
    @Override
    String nodeId();

    @Override
    String nodeName();

    McpTool.Config config();

    @Override
    boolean enabled();

    @Override
    default String name() {
      return config().nameStripped();
    }

    @Override
    default ObjectNode definition() {
      McpTool.Config c = config();
      ObjectNode t = Protocol.NODES.objectNode();
      t.put("name", c.nameStripped());
      if (c.description() != null && !c.description().isBlank()) {
        t.put("description", c.description().strip());
      }
      t.set("inputSchema", ToolSchemas.inputSchema(c.inputsOrNone()));
      return t;
    }

    @Override
    default List<String> check(JsonNode arguments) {
      return ToolSchemas.check(config().inputsOrNone(), arguments);
    }

    @Override
    default int waitSeconds() {
      return config().waitSecondsOrDefault();
    }

    @Override
    default String errorFlag() {
      return config().errorFlag();
    }

    /**
     * Hands one call to the node: it emits the arguments as a message and holds {@code caller}
     * until a reply reaches its reply connector, the deadline passes, or the exchange cannot
     * finish; the caller is called once, whichever comes first.
     *
     * @throws com.modcron.node.MemberGone the node went away or was redeployed (caller not kept)
     * @throws com.modcron.node.TriggerDisabled the node was disabled meanwhile (caller not kept)
     * @throws com.modcron.node.Overloaded the flow is backed up (caller not kept)
     * @throws com.modcron.node.NodeError the node refused or failed to take the call, in words
     *     (caller not kept)
     */
    @Override
    void call(JsonNode arguments, Duration deadline, HeldCaller caller) throws com.modcron.node.NodeError;
  }
}

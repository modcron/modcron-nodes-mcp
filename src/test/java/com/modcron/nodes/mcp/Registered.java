// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.NodeType;

/**
 * MCP Tool and MCP Error as the node types they become with the server's endpoint API (Node API
 * 0.8), for the tests until then: the plugin jar registers neither yet. Their descriptors move back
 * onto the classes with the endpoint adapter.
 */
public final class Registered {
  private Registered() {}

  @NodeType(
      id = "mcp-tool",
      name = "MCP Tool",
      category = "triggers",
      icon = "tool",
      takesOutsideInput = true,
      replyConnector = true,
      description =
          "One tool that AI agents can call on an MCP endpoint. Each call is one message, with the"
              + " agent's arguments as the payload; the message that reaches this node's reply"
              + " connector is the tool's result, sent to the agent as it is: a text payload as text,"
              + " any other payload as its JSON (and, for an object, as structured content too), a"
              + " payload that already is a tool result ({\"content\": [...]}) unchanged. A reply"
              + " whose error flag (payload.isError) is true is a tool error. Wire error outputs"
              + " through MCP Error to the reply connector so the agent hears about failures in"
              + " words. No reply within the wait time: the agent is told the tool did not answer in"
              + " time. The arguments are checked against the inputs before the flow sees them. A"
              + " disabled tool leaves the agents' list.")
  public static class Tool extends McpTool {}

  @NodeType(
      id = "mcp-error",
      name = "MCP Error",
      category = "general",
      icon = "alert-triangle",
      simulateSafe = true,
      description =
          "Turns a failed message into a tool error for the agent. Wire the error outputs of a"
              + " tool's flow into it, and its output to the MCP Tool's reply connector: the agent"
              + " then reads what went wrong, in words, and can correct its call. The text comes from"
              + " the template (by default the failing node's name and its error words); the payload"
              + " becomes a tool result with the error flag (payload.isError) set.")
  public static class Error extends McpError {}
}

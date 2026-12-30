// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.NodeError;
import java.time.Duration;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One tool as an endpoint offers it to agents, under one name: an MCP Tool node, or one of the
 * remote tools an MCP Bridge node offers. The endpoint's protocol code sees only this.
 */
interface OfferedTool {
  /** The name agents call it by, as offered. */
  String name();

  /** The node that offers it. */
  String nodeId();

  String nodeName();

  /** The node is enabled: a disabled node's tools are not offered. */
  boolean enabled();

  /**
   * Null while the tool is offered; otherwise why it is not, in words for the agent: it is left out
   * of the list, and a call by an agent with an older list is answered with these words.
   */
  default String unavailable() {
    return null;
  }

  /** Its entry in the tool list: at least the name and the input schema. */
  ObjectNode definition();

  /** What is wrong with these arguments, in words for the agent; empty when they fit. */
  List<String> check(JsonNode arguments);

  int waitSeconds();

  /** Where in a reply a true value marks it as a tool error. */
  String errorFlag();

  /**
   * A reply that carries an error record (it came from an error output) and is not flagged is a
   * tool error in the error's words, never a result: the payload of such a message is what reached
   * the failing node, not what the tool made.
   */
  default boolean errorRecordIsToolError() {
    return false;
  }

  /**
   * Hands one call to the node: as {@link EndpointHost.ToolMember#call}, which says what it may
   * throw; the caller is called once.
   */
  void call(JsonNode arguments, Duration deadline, HeldCaller caller) throws NodeError;
}

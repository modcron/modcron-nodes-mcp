// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.ErrorRecord;
import com.modcron.node.Message;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The message that reaches an MCP Tool's reply connector, as the tool's result. It relays what it
 * is given and nothing more:
 *
 * <ul>
 *   <li>a payload that already is a tool result ({@code content}: a list of blocks, each with a
 *       {@code type}) goes as it is: its {@code content} and {@code structuredContent};
 *   <li>a string becomes one text block;
 *   <li>anything else becomes one text block of its JSON, and, when it is a JSON object, also the
 *       {@code structuredContent};
 *   <li>no payload: no content.
 * </ul>
 *
 * The result shares the payload's nodes (no copy: it is only written out, never changed).
 *
 * <p>The result is a tool error when the value at the error flag path (by default {@code
 * payload.isError}) is true.
 */
final class ToolResults {
  private ToolResults() {}

  static final String DEFAULT_ERROR_FLAG = "payload.isError";

  static ObjectNode fromReply(Message reply, String errorFlagPath) {
    return fromReply(reply, errorFlagPath, false);
  }

  /**
   * @param errorRecordIsToolError a reply that carries an error record, is not flagged and whose
   *     payload could still be the call's arguments (none, or an object that is not a tool result)
   *     becomes a tool error in the error's words, not a result made of its payload. A text or a tool
   *     result is the answer a node after the failure made, and is sent as it is: the record stays
   *     on a message through every later node, so a flow that repairs a failed call could not
   *     answer otherwise.
   */
  static ObjectNode fromReply(Message reply, String errorFlagPath, boolean errorRecordIsToolError) {
    boolean flagged = isFlagged(reply, errorFlagPath);
    if (!flagged && errorRecordIsToolError && reply.error() != null && couldBeArguments(reply.payload())) {
      ErrorRecord e = reply.error();
      String what = e.what() == null || e.what().isBlank() ? "it failed." : e.what().strip();
      String node = e.nodeName() == null || e.nodeName().isBlank() ? "A node of the tool's flow" : e.nodeName().strip();
      return Protocol.toolError(node + " failed: " + what);
    }
    ObjectNode result = fromPayload(reply.payload());
    if (flagged) {
      result.put("isError", true);
    }
    return result;
  }

  static ObjectNode fromPayload(JsonNode payload) {
    ObjectNode result = Protocol.NODES.objectNode();
    if (payload == null || payload.isNull() || payload.isMissingNode()) {
      result.putArray("content");
    } else if (isToolResult(payload)) {
      result.set("content", payload.get("content"));
      JsonNode structured = payload.get("structuredContent");
      if (structured != null && structured.isObject()) {
        result.set("structuredContent", structured);
      }
    } else if (payload.isString()) {
      result.putArray("content").add(Protocol.text(payload.stringValue()));
    } else {
      result.putArray("content").add(Protocol.text(payload.toString()));
      if (payload.isObject()) {
        result.set("structuredContent", payload);
      }
    }
    return result;
  }

  /** No payload, or an object that is not a tool result: what a failed node received, unchanged. */
  static boolean couldBeArguments(JsonNode payload) {
    return payload == null || payload.isNull() || payload.isMissingNode() || (payload.isObject() && !isToolResult(payload));
  }

  /** An object whose {@code content} is a list of content blocks, each with a type. */
  static boolean isToolResult(JsonNode payload) {
    if (!payload.isObject()) return false;
    JsonNode content = payload.get("content");
    if (content == null || !content.isArray()) return false;
    for (JsonNode block : (ArrayNode) content) {
      if (!block.isObject() || !block.path("type").isString()) return false;
    }
    return true;
  }

  static boolean isFlagged(Message reply, String errorFlagPath) {
    String path = errorFlagPath == null || errorFlagPath.isBlank() ? DEFAULT_ERROR_FLAG : errorFlagPath.strip();
    JsonNode flag;
    try {
      flag = reply.valueAt(path);
    } catch (RuntimeException e) {
      return false; // an invalid path is refused by the draft check; never fail a reply on it
    }
    return flag != null && flag.isBoolean() && flag.asBoolean();
  }
}

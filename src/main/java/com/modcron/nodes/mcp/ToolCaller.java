// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.HttpReply;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.Message;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import com.modcron.node.PendingReply;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The agent waiting for one tool call, held while the flow runs. However the call ends, the agent
 * gets a tool result: the reply, or words saying why there is none. Handing over the answer only
 * completes the request's pending answer; the listener writes it.
 */
final class ToolCaller implements HeldCaller {
  private final PendingReply reply;
  private final Function<ObjectNode, ObjectNode> envelope;
  private final OfferedTool tool;
  private final NodeMemory memory;

  /** Gives back the request's memory: the call has ended. */
  private final Runnable ended;

  /**
   * @param envelope makes a tool result into the JSON-RPC response to this request (its id, the
   *     protocol revision's fields)
   */
  ToolCaller(
      PendingReply reply,
      Function<ObjectNode, ObjectNode> envelope,
      OfferedTool tool,
      NodeMemory memory,
      Runnable ended) {
    this.ended = ended;
    this.reply = reply;
    this.envelope = envelope;
    this.tool = tool;
    this.memory = memory;
  }

  @Override
  public Answered answer(Message message) {
    try {
      return answerWith(message);
    } finally {
      ended.run();
    }
  }

  private Answered answerWith(Message message) {
    if (!reply.isOpen()) {
      return Answered.earlier();
    }
    Size size = sizeOf(message.payload());
    long length = size.json();
    MemoryLease lease;
    try {
      lease = memory.reserve(estimate(size));
    } catch (Overloaded e) {
      return hand(
          Protocol.toolError(
              "The tool '"
                  + tool.name()
                  + "' ran, but its result ("
                  + size(length)
                  + ") is more than this server can send just now. It has done what it does:"
                  + " check before calling it again, and ask for less."));
    }
    try (lease) {
      return hand(ToolResults.fromReply(message, tool.errorFlag(), tool.errorRecordIsToolError()));
    }
  }

  /**
   * A payload's JSON length, and the length of the answer it makes, both counted without building
   * either.
   *
   * @param json the payload as JSON
   * @param answer the answer's bytes, at most: the payload written once as JSON and, unless it is
   *     a string or already a tool result, once more as the text block (every quote and backslash
   *     escaped)
   * @param textBlock the characters of a text block built from the payload's JSON (0 when none is
   *     built: a string payload's text is its own)
   */
  record Size(long json, long answer, long textBlock) {}

  static Size sizeOf(JsonNode payload) {
    if (payload == null || payload.isNull() || payload.isMissingNode()) return new Size(0, 0, 0);
    long[] n = {0, 0}; // JSON bytes, and the quotes and backslashes among them
    measure(payload, n);
    long json = n[0];
    if (payload.isString() || ToolResults.isToolResult(payload)) return new Size(json, json, 0);
    return new Size(json, json + json + n[1], json);
  }

  /**
   * Adds a value's length as compact UTF-8 JSON to {@code n[0]} and its quotes and backslashes to
   * {@code n[1]}, walking the tree: nothing is written or built, so measuring costs no memory
   * whatever the size (writing it out to count would allocate a buffer the size of its longest
   * string, before anything is reserved).
   */
  static void measure(JsonNode root, long[] n) {
    java.util.ArrayDeque<JsonNode> todo = new java.util.ArrayDeque<>();
    todo.push(root);
    while (!todo.isEmpty()) {
      JsonNode v = todo.pop();
      if (v.isObject()) {
        int fields = 0;
        for (java.util.Map.Entry<String, JsonNode> e : v.properties()) {
          string(e.getKey(), n);
          n[0]++; // :
          todo.push(e.getValue());
          fields++;
        }
        n[0] += 2 + Math.max(0, fields - 1);
      } else if (v.isArray()) {
        n[0] += 2 + Math.max(0, v.size() - 1);
        for (JsonNode item : v) todo.push(item);
      } else if (v.isString()) {
        string(v.stringValue(), n);
      } else if (v.isNumber()) {
        n[0] += v.numberValue().toString().length() + 8; // may be written longer (exponent)
      } else if (v.isBoolean()) {
        n[0] += v.asBoolean() ? 4 : 5;
      } else if (v.isNull()) {
        n[0] += 4;
      } else {
        n[0] += 64; // binary, POJO: rare in a payload; a bound for the envelope only
      }
    }
  }

  /** A string's length as a JSON string, UTF-8, with its escapes. */
  private static void string(String s, long[] n) {
    long len = 2;
    n[1] += 2;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c == '"' || c == '\\') {
        len += 2;
        n[1] += 2; // as text inside text, the escape's backslash is escaped too
      } else if (c < 0x20) len += 6;
      else if (c < 0x80) len += 1;
      else if (c < 0x800) len += 2;
      else len += 3;
    }
    n[0] += len;
  }

  /**
   * What answering holds at once: the text block (if one is built), the answer's bytes while they
   * are written, the copy the answer keeps, and the copy the listener writes from (both are made
   * whatever the plugin does).
   */
  static long estimate(Size size) {
    return MemoryEstimate.text(size.textBlock()) + 4 * MemoryEstimate.bytes(size.answer()) + 4096;
  }

  private static String size(long bytes) {
    return bytes >= 1 << 20 ? (bytes >> 20) + " MB" : Math.max(1, bytes >> 10) + " KB";
  }

  @Override
  public Answered timedOut() {
    ended.run();
    return hand(Protocol.toolError(timedOutWords(tool.name(), tool.waitSeconds())));
  }

  @Override
  public Answered gone(String why) {
    ended.run();
    return hand(
        Protocol.toolError(
            "The tool '"
                + tool.name()
                + "' could not finish this call: it was stopped or changed meanwhile, and may have"
                + " done part of its work. Check before calling it again."));
  }

  static String timedOutWords(McpTool.Config config) {
    return timedOutWords(config.nameStripped(), config.waitSecondsOrDefault());
  }

  static String timedOutWords(String name, int waitSeconds) {
    return "The tool '"
        + name
        + "' did not answer in time (it waits "
        + waitSeconds
        + " s). It may still finish its work: check before calling it again.";
  }

  private Answered hand(ObjectNode result) {
    byte[] body = Protocol.JSON.writeValueAsBytes(envelope.apply(result));
    HttpReply answer = new HttpReply(200, java.util.Map.of("Content-Type", "application/json"), body);
    return reply.send(answer) ? new Answered(200, body.length) : Answered.earlier();
  }
}

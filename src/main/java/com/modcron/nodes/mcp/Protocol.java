// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * The words of the Model Context Protocol this plugin speaks: versions, methods, error codes and
 * the JSON-RPC envelopes. The current revision (2026-07-28) is stateless: every request carries
 * its version in {@code params._meta}. Earlier revisions open with {@code initialize}; this
 * endpoint answers those too, without sessions.
 */
final class Protocol {
  private Protocol() {}

  /**
   * Without pooled buffers: a pool keeps the buffers a large body or result grew to, uncounted,
   * after the call that grew them has ended.
   */
  static final JsonMapper JSON =
      JsonMapper.builder(
              tools.jackson.core.json.JsonFactory.builder()
                  .recyclerPool(tools.jackson.core.util.JsonRecyclerPools.nonRecyclingPool())
                  .build())
          .build();
  static final JsonNodeFactory NODES = JsonNodeFactory.instance;

  /** The stateless revision: version and capabilities in every request's {@code _meta}. */
  static final String MODERN = "2026-07-28";

  /** Revisions that open with {@code initialize}, newest first. */
  static final List<String> LEGACY = List.of("2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

  /** Every revision answered, newest first. */
  static final List<String> SUPPORTED =
      List.of(MODERN, "2025-11-25", "2025-06-18", "2025-03-26", "2024-11-05");

  /** What a request without an MCP-Protocol-Version header is taken to be (the transport's rule). */
  static final String NO_HEADER_VERSION = "2025-03-26";

  // _meta keys of the stateless revision
  static final String META_VERSION = "io.modelcontextprotocol/protocolVersion";
  static final String META_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities";
  static final String META_CLIENT = "io.modelcontextprotocol/clientInfo";
  static final String META_SERVER = "io.modelcontextprotocol/serverInfo";

  // HTTP headers
  static final String H_VERSION = "mcp-protocol-version";
  static final String H_METHOD = "mcp-method";
  static final String H_NAME = "mcp-name";
  static final String H_SESSION = "mcp-session-id";

  // JSON-RPC and MCP error codes
  static final int PARSE_ERROR = -32700;
  static final int INVALID_REQUEST = -32600;
  static final int METHOD_NOT_FOUND = -32601;
  static final int INVALID_PARAMS = -32602;
  static final int INTERNAL_ERROR = -32603;
  static final int HEADER_MISMATCH = -32020;
  static final int UNSUPPORTED_VERSION = -32022;

  /**
   * A refused key: an application code, outside the range JSON-RPC reserves, as the specification
   * asks of codes it does not define.
   */
  static final int UNAUTHORIZED = -31001;

  /** The software this endpoint reports itself as. */
  static final String SERVER_NAME = "Modcron";

  static boolean isModern(String version) {
    return MODERN.equals(version);
  }

  static boolean isLegacy(String version) {
    return LEGACY.contains(version);
  }

  static ObjectNode result(JsonNode id, ObjectNode result) {
    ObjectNode r = NODES.objectNode();
    r.put("jsonrpc", "2.0");
    r.set("id", id == null ? NODES.nullNode() : id);
    r.set("result", result);
    return r;
  }

  static ObjectNode error(JsonNode id, int code, String message) {
    return error(id, code, message, null);
  }

  static ObjectNode error(JsonNode id, int code, String message, JsonNode data) {
    ObjectNode r = NODES.objectNode();
    r.put("jsonrpc", "2.0");
    r.set("id", id == null ? NODES.nullNode() : id); // JSON-RPC 2.0: null when it could not be read
    ObjectNode e = r.putObject("error");
    e.put("code", code);
    e.put("message", message);
    if (data != null) {
      e.set("data", data);
    }
    return r;
  }

  /** A text content block. */
  static ObjectNode text(String text) {
    ObjectNode t = NODES.objectNode();
    t.put("type", "text");
    t.put("text", text);
    return t;
  }

  /** A tool result that tells the agent, in words, that the tool failed. */
  static ObjectNode toolError(String words) {
    ObjectNode r = NODES.objectNode();
    r.putArray("content").add(text(words));
    r.put("isError", true);
    return r;
  }
}

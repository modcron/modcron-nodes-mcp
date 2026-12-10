// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HttpReply;
import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The MCP endpoint run by a real engine with an MCP Tool as its member (the test harness starts the
 * endpoint service with the node): the requests go to the endpoint's path, the calls reach the
 * node's output. The harness wires no reply connector, so a call ends with the wait running out.
 */
class EndpointHarnessTest {
  static final String META =
      "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
          + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

  static NodeHarness weather() {
    return NodeHarness.of(McpTool.class)
        .service("home", TestEndpoint.settings(60, List.of()))
        .config(
            Map.of(
                "endpoint", "home", "name", "weather", "description", "The weather.", "waitSeconds", 1,
                "inputs", List.of(Map.of("name", "city", "type", "string", "required", true, "description", "c"))))
        .start();
  }

  static HttpReply post(NodeHarness h, String key, String method, String name, String params) {
    Map<String, String> headers = new java.util.HashMap<>(Map.of(
        "Authorization", "Bearer " + key,
        "Content-Type", "application/json",
        "MCP-Protocol-Version", "2026-07-28",
        "Mcp-Method", method));
    if (name != null) headers.put("Mcp-Name", name);
    String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":{"
        + (params.isEmpty() ? "" : params + ",") + META + "}}";
    return h.http("POST", "/mcp/home", headers, body.getBytes(StandardCharsets.UTF_8), Duration.ofSeconds(10));
  }

  static JsonNode json(HttpReply r) {
    return Protocol.JSON.readTree(new String(r.body(), StandardCharsets.UTF_8));
  }

  @Test
  void theToolIsListedItsCallReachesTheNodeAndTheWaitRunningOutIsAToolError() {
    try (NodeHarness h = weather()) {
      JsonNode list = json(post(h, TestEndpoint.KEY, "tools/list", null, ""));
      assertThat(list.at("/result/tools/0/name").asString()).isEqualTo("weather");
      assertThat(list.at("/result/tools/0/description").asString()).isEqualTo("The weather.");

      HttpReply called = post(h, TestEndpoint.KEY, "tools/call", "weather", "\"name\":\"weather\",\"arguments\":{\"city\":\"Leeds\"}");
      assertThat(h.next("out").payload().toString()).isEqualTo("{\"city\":\"Leeds\"}");
      JsonNode result = json(called);
      assertThat(result.at("/result/isError").asBoolean()).isTrue();
      assertThat(result.at("/result/content/0/text").asString()).contains("'weather' did not answer in time");
    }
  }

  @Test
  void aWrongKeyIsRefusedAndWrongArgumentsNeverReachTheNode() {
    try (NodeHarness h = weather()) {
      assertThat(post(h, "not-the-key", "tools/list", null, "").status()).isEqualTo(401);
      JsonNode wrong = json(post(h, TestEndpoint.KEY, "tools/call", "weather", "\"name\":\"weather\",\"arguments\":{}"));
      assertThat(wrong.at("/result/content/0/text").asString()).contains("'city' is required");
      h.expectNothing(Duration.ofMillis(300));
    }
  }
}

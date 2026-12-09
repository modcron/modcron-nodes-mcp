// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema.CallToolRequest;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.TextContent;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.net.http.HttpRequest;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The endpoint as an agent on an earlier revision (2025-11-25 and before, opening with initialize)
 * sees it: the official Java SDK's legacy client. No session is kept.
 */
class LegacyClientTest {
  TestEndpoint endpoint;
  HttpFront front;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    front = new HttpFront(new McpServer(endpoint));
  }

  @AfterEach
  void stop() {
    front.close();
  }

  McpSyncClient client(String key) {
    var transport =
        HttpClientStreamableHttpTransport.builder(front.base())
            .endpoint("/mcp/home")
            .requestBuilder(HttpRequest.newBuilder().header("Authorization", "Bearer " + key))
            .build();
    return McpClient.sync(transport).requestTimeout(Duration.ofSeconds(20)).build();
  }

  static String text(CallToolResult r) {
    return ((TextContent) r.content().getFirst()).text();
  }

  @Test
  void initializesListsAndCalls() {
    endpoint.deploy(
        tool("weather", null, input("city", "string", true)),
        a -> message("\"Rain in " + a.get("city").stringValue() + "\""));
    endpoint.deploy(tool("alarm", null), a -> message("{\"armed\":true}"));
    try (McpSyncClient c = client(TestEndpoint.KEY)) {
      var init = c.initialize();
      assertThat(init.protocolVersion()).isEqualTo("2025-11-25");
      assertThat(init.serverInfo().name()).isEqualTo("Home");
      assertThat(init.instructions()).isEqualTo("Tools for the house.");
      assertThat(c.listTools().tools()).extracting(Tool::name).containsExactly("alarm", "weather");
      CallToolResult r = c.callTool(new CallToolRequest("weather", Map.of("city", "York")));
      assertThat(text(r)).isEqualTo("Rain in York");
      CallToolResult s = c.callTool(new CallToolRequest("alarm", Map.of()));
      assertThat(s.structuredContent()).isEqualTo(Map.of("armed", true));
    }
  }

  @Test
  void toolsListFollowsDisables() {
    var weather = endpoint.deploy(tool("weather", null), a -> null);
    endpoint.deploy(tool("alarm", null), a -> null);
    try (McpSyncClient c = client(TestEndpoint.KEY)) {
      c.initialize();
      assertThat(c.listTools().tools()).extracting(Tool::name).containsExactly("alarm", "weather");
      weather.enabled = false;
      assertThat(c.listTools().tools()).extracting(Tool::name).containsExactly("alarm");
    }
  }

  @Test
  void aTimeoutAndAnErrorAreToolErrorsInWords() {
    endpoint.deploy(tool("slow", 1), a -> null);
    endpoint.deploy(tool("broken", null), a -> message("{\"content\":[{\"type\":\"text\",\"text\":\"Lookup failed: no such city\"}],\"isError\":true}"));
    try (McpSyncClient c = client(TestEndpoint.KEY)) {
      c.initialize();
      CallToolResult slow = c.callTool(new CallToolRequest("slow", Map.of()));
      assertThat(slow.isError()).isTrue();
      assertThat(text(slow)).contains("did not answer in time");
      CallToolResult broken = c.callTool(new CallToolRequest("broken", Map.of()));
      assertThat(broken.isError()).isTrue();
      assertThat(text(broken)).isEqualTo("Lookup failed: no such city");
    }
  }

  @Test
  void wrongArgumentsAndAnUnknownToolAreAnsweredInWords() {
    var weather =
        endpoint.deploy(tool("weather", null, input("city", "string", true)), a -> message("\"ok\""));
    try (McpSyncClient c = client(TestEndpoint.KEY)) {
      c.initialize();
      CallToolResult missing = c.callTool(new CallToolRequest("weather", Map.of()));
      assertThat(missing.isError()).isTrue();
      assertThat(text(missing)).contains("'city' is required");
      CallToolResult wrongType = c.callTool(new CallToolRequest("weather", Map.of("city", true)));
      assertThat(text(wrongType)).contains("'city' must be a string, not a boolean");
      assertThatThrownBy(() -> c.callTool(new CallToolRequest("forecast", Map.of())))
          .hasMessageContaining("Unknown tool: forecast");
    }
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aWrongKeyIsRefused() {
    try (McpSyncClient c = client("wrong")) {
      assertThatThrownBy(c::initialize).isNotNull();
    }
  }
}

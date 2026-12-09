// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** The endpoint as an agent on the stateless revision (2026-07-28) sees it: the official Java SDK's modern client. */
class ModernClientTest {
  TestEndpoint endpoint;
  HttpFront front;
  HttpClientMcpTransport transport;
  McpSyncClient client;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    front = new HttpFront(new McpServer(endpoint));
    transport = transport(TestEndpoint.KEY);
    client = McpClient.sync(transport).clientInfo(Implementation.builder("test-agent", "1.0").build()).build();
  }

  HttpClientMcpTransport transport(String key) {
    return HttpClientMcpTransport.builder(front.url())
        .requestCustomizer(
            McpHttpRequestCustomizer.fromSync(
                (request, headers, context) -> headers.set("Authorization", "Bearer " + key)))
        .build();
  }

  @AfterEach
  void stop() {
    front.close();
  }

  static String text(CallToolResult r) {
    return ((TextContent) r.content().getFirst()).text();
  }

  @Test
  void discoverSaysWhoTheEndpointIsAndWhatItSpeaks() {
    var d = client.discover();
    assertThat(d.supportedVersions()).contains("2026-07-28", "2025-11-25");
    assertThat(d.instructions()).isEqualTo("Tools for the house.");
    assertThat(d.capabilities().tools()).isNotNull();
  }

  @Test
  void listsTheEnabledToolsByNameWithTheirInputs() {
    endpoint.deploy(tool("weather", null, input("city", "string", true), input("days", "integer", false)), a -> null);
    endpoint.deploy(tool("alarm", null), a -> null);
    List<Tool> tools = client.listTools().list().tools();
    assertThat(tools).extracting(Tool::name).containsExactly("alarm", "weather");
    Tool weather = tools.get(1);
    assertThat(weather.description()).isEqualTo("Does weather.");
    assertThat(weather.inputSchema().toString()).contains("city", "days", "integer", "required");
  }

  @Test
  void toolsListFollowsDeploysAndDisables() {
    var weather = endpoint.deploy(tool("weather", null), a -> null);
    assertThat(client.listTools().list().tools()).extracting(Tool::name).containsExactly("weather");

    var alarm = endpoint.deploy(tool("alarm", null), a -> null);
    assertThat(client.listTools().list().tools()).extracting(Tool::name).containsExactly("alarm", "weather");

    weather.enabled = false;
    assertThat(client.listTools().list().tools()).extracting(Tool::name).containsExactly("alarm");

    weather.enabled = true;
    endpoint.undeploy(alarm);
    assertThat(client.listTools().list().tools()).extracting(Tool::name).containsExactly("weather");
  }

  @Test
  void aCallRunsTheFlowWithTheArgumentsAndRelaysItsReply() {
    var weather =
        endpoint.deploy(
            tool("weather", null, input("city", "string", true)),
            a -> message("\"Sunny in " + a.get("city").stringValue() + "\""));
    CallToolResult r = client.tool("weather").arguments(Map.of("city", "Leeds")).call();
    assertThat(r.isError()).isNotEqualTo(Boolean.TRUE);
    assertThat(text(r)).isEqualTo("Sunny in Leeds");
    assertThat(weather.arguments.getFirst().toString()).isEqualTo("{\"city\":\"Leeds\"}");
  }

  @Test
  void anObjectReplyIsStructuredContentAndItsJson() {
    endpoint.deploy(tool("weather", null), a -> message("{\"temp\":21,\"sky\":\"clear\"}"));
    CallToolResult r = client.tool("weather").call();
    assertThat(text(r)).isEqualTo("{\"temp\":21,\"sky\":\"clear\"}");
    assertThat(r.structuredContent()).isEqualTo(Map.of("temp", 21, "sky", "clear"));
  }

  @Test
  void aReplyWithTheErrorFlagIsAToolError() {
    endpoint.deploy(tool("weather", null), a -> message("{\"content\":[{\"type\":\"text\",\"text\":\"Fetch failed: 503\"}],\"isError\":true}"));
    CallToolResult r = client.tool("weather").call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).isEqualTo("Fetch failed: 503");
  }

  @Test
  void noReplyInTimeGivesTheAgentWords() {
    endpoint.deploy(tool("slow", 1), a -> null);
    CallToolResult r = client.tool("slow").call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).contains("'slow' did not answer in time", "1 s");
  }

  @Test
  void argumentsThatDoNotFitAreRefusedInWordsAndTheFlowNeverSeesThem() {
    var weather = endpoint.deploy(tool("weather", null, input("city", "string", true)), a -> message("\"ok\""));
    CallToolResult r = client.tool("weather").arguments(Map.of("town", 3)).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).contains("'city' is required", "'town' is not an input");
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void anArgumentOfTheWrongTypeIsAToolErrorNamingTheTypeWanted() {
    var weather =
        endpoint.deploy(
            tool("weather", null, input("city", "string", true), input("days", "integer", false)),
            a -> message("\"ok\""));
    CallToolResult r = client.tool("weather").arguments(Map.of("city", "Leeds", "days", "three")).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).contains("'days' must be an integer, not a string");
    CallToolResult s = client.tool("weather").arguments(Map.of("city", 42)).call();
    assertThat(text(s)).contains("'city' must be a string, not an integer");
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aWrongKeyIsRefused() {
    endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    McpSyncClient stranger = McpClient.sync(transport("not-the-key")).build();
    assertThatThrownBy(() -> stranger.listTools().list()).hasMessageContaining("401");
    assertThatThrownBy(() -> stranger.tool("weather").call()).hasMessageContaining("401");
  }

  @Test
  void callsOverTheLimitAreNotRun() throws Exception {
    endpoint.settings = TestEndpoint.settings(2, List.of());
    front.close();
    front = new HttpFront(new McpServer(endpoint));
    HttpClientMcpTransport t = transport(TestEndpoint.KEY);
    {
      var weather = endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
      McpSyncClient c = McpClient.sync(t).build();
      assertThat(c.tool("weather").call().isError()).isNotEqualTo(Boolean.TRUE);
      assertThat(c.tool("weather").call().isError()).isNotEqualTo(Boolean.TRUE);
      CallToolResult third = c.tool("weather").call();
      assertThat(third.isError()).isTrue();
      assertThat(text(third)).contains("Too many calls", "2 a minute", "try again in");
      assertThat(weather.calls.get()).isEqualTo(2);
    }
  }

  @Test
  void aDisabledToolCannotBeCalled() {
    var weather = endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    Tool listed = client.listTools().list().tools().getFirst();
    weather.enabled = false;
    // a client that kept the old listing is told by the endpoint
    assertThatThrownBy(() -> client.tool(listed).call()).hasMessageContaining("Unknown tool: weather");
    assertThat(weather.calls.get()).isZero();
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.client.McpClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** MCP Call against the official SDK's servers of both kinds, and against this plugin's own endpoint. */
class McpCallTest {
  static SdkServers sdk;

  @BeforeAll
  static void start() throws Exception {
    sdk = new SdkServers();
  }

  @AfterAll
  static void stop() throws Exception {
    sdk.close();
  }

  static NodeHarness call(RemoteServer server, String tool, Integer wait) {
    Map<String, Object> config = new java.util.HashMap<>(Map.of("server", "remote", "tool", tool));
    if (wait != null) config.put("waitSeconds", wait);
    return NodeHarness.of(McpCall.class).service("remote", server).config(config).start();
  }

  static RemoteServer at(String url, String protocol) {
    return new RemoteServer(url, null, null, protocol);
  }

  // ---------------------------------------------------------------- the SDK's servers

  @Test
  void callsAToolOfTheSdksStatelessServer() {
    try (NodeHarness h = call(at(sdk.modernUrl(), "auto"), "weather", null)) {
      h.send("{\"city\":\"Leeds\",\"days\":2}");
      Message out = h.next("out");
      assertThat(out.payload().path("text").asString()).isEqualTo("Sunny in Leeds");
      assertThat(out.payload().at("/structuredContent/temp").asInt()).isEqualTo(21);
      assertThat(out.payload().at("/content/0/type").asString()).isEqualTo("text");
    }
  }

  @Test
  void mirrorsAnArgumentIntoTheHeaderTheToolAsksFor() {
    // the SDK's server refuses a call whose Mcp-Param header is missing or does not match
    try (NodeHarness h = call(at(sdk.modernUrl(), "2026-07-28"), "echo", null)) {
      h.send("{\"text\":\"Hello, 世界\"}");
      assertThat(h.next("out").payload().path("text").asString()).isEqualTo("Hello, 世界");
    }
  }

  @Test
  void callsAToolOfTheSdksInitializeServerWithItsSession() {
    for (String protocol : List.of("auto", "initialize")) {
      try (NodeHarness h = call(at(sdk.legacyUrl(), protocol), "weather", null)) {
        h.send("{\"city\":\"York\"}");
        Message out = h.next("out");
        assertThat(out.payload().path("text").asString()).as(protocol).isEqualTo("Sunny in York");
        assertThat(out.payload().at("/structuredContent/city").asString()).isEqualTo("York");
      }
    }
  }

  @Test
  void aToolErrorLeavesByTheErrorOutputWithTheToolsWords() {
    for (String url : List.of(sdk.modernUrl(), sdk.legacyUrl())) {
      try (NodeHarness h = call(at(url, "auto"), "fail", null)) {
        h.send("{}");
        Message failed = h.nextError();
        assertThat(failed.error().what()).as(url).contains("The tool 'fail' answered with an error: Lookup failed: no such city");
        assertThat(failed.payload().at("/content/0/text").asString()).isEqualTo("Lookup failed: no such city");
      }
    }
  }

  @Test
  void argumentsThatDoNotFitTheSchemaAreNotSent() {
    int before = sdk.calls.get();
    try (NodeHarness h = call(at(sdk.modernUrl(), "auto"), "weather", null)) {
      h.send("{\"days\":0,\"country\":\"UK\"}");
      String words = h.nextError().error().what();
      assertThat(words)
          .contains("was not called")
          .contains("arguments.city is required")
          .contains("arguments.days must be at least 1")
          .contains("arguments.country is not an input of this tool");
    }
    assertThat(sdk.calls.get()).isEqualTo(before);
  }

  @Test
  void anUnknownToolIsToldWithTheToolsThereAre() {
    try (NodeHarness h = call(at(sdk.modernUrl(), "auto"), "forecast", null)) {
      h.send("{}");
      assertThat(h.nextError().error().what()).contains("no tool 'forecast'", "big, echo, fail, slow, weather");
    }
  }

  @Test
  void aCallThatOutlastsTheWaitIsSentOnceAndSaysItMayHaveRun() throws Exception {
    for (String url : List.of(sdk.modernUrl(), sdk.legacyUrl())) {
      int before = sdk.slowCalls.get();
      try (NodeHarness h = call(at(url, "auto"), "slow", 1)) {
        h.send("{}");
        String words = h.nextError().error().what();
        assertThat(words).as(url).containsAnyOf("may have been carried out", "may or may not have been carried out");
      }
      Thread.sleep(3500); // past the tool's own time: a second call would have arrived by now
      assertThat(sdk.slowCalls.get() - before).as(url).isEqualTo(1);
    }
  }

  static NodeHarness simulated(RemoteServer server, String tool) {
    return NodeHarness.of(McpCall.class)
        .service("remote", server)
        .config(Map.of("server", "remote", "tool", tool))
        .simulating(true)
        .start();
  }

  @Test
  void anAnswerTooLargeToReadOnTheSmallestServerSaysTheToolWasCalledOnce() {
    for (String url : List.of(sdk.modernUrl(), sdk.legacyUrl())) {
      int before = sdk.bigCalls.get();
      try (NodeHarness h =
          NodeHarness.of(McpCall.class)
              .service("remote", at(url, "auto"))
              .config(Map.of("server", "remote", "tool", "big"))
              .smallestServer()
              .start()) {
        h.send("{}");
        String words = h.nextError().error().what();
        assertThat(words)
            .as(url)
            .contains("The call of the tool 'big' was sent and may have been carried out; its answer could not be read")
            .contains("check before sending it again");
      }
      assertThat(sdk.bigCalls.get() - before).as(url).isEqualTo(1);
    }
  }

  @Test
  void simulateChecksTheArgumentsAgainstTheListedToolButNeverCallsIt() {
    int before = sdk.calls.get();
    for (String url : List.of(sdk.modernUrl(), sdk.legacyUrl())) {
      try (NodeHarness h = simulated(at(url, "auto"), "weather")) {
        h.send("{\"city\":\"Leeds\"}");
        Message out = h.next("out");
        assertThat(out.payload().path("simulated").asBoolean()).isTrue();
        assertThat(out.payload().path("checked").asBoolean()).as(url).isTrue();
        assertThat(out.payload().at("/arguments/city").asString()).isEqualTo("Leeds");
        h.send("{\"days\":0}");
        assertThat(h.nextError().error().what()).contains("would not be called", "arguments.city is required");
      }
      try (NodeHarness h = simulated(at(url, "auto"), "forecast")) {
        h.send("{}");
        assertThat(h.nextError().error().what()).contains("no tool 'forecast'");
      }
    }
    assertThat(sdk.calls.get()).isEqualTo(before);
  }

  @Test
  void simulateSaysSoWhenTheToolsCannotBeListedAndStillDoesNotCall() throws Exception {
    int port;
    try (var s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort(); // closed again: nothing listens there
    }
    try (NodeHarness h = simulated(at("http://127.0.0.1:" + port + "/mcp", "auto"), "weather")) {
      h.send("{\"city\":\"Leeds\"}");
      Message out = h.next("out");
      assertThat(out.payload().path("checked").asBoolean()).isFalse();
      assertThat(out.payload().path("note").asString()).contains("could not be listed", "does not call the tool");
    }
  }

  @Test
  void aServerNothingAnswersAtIsNamedWithItsAddressAndNoJavaName() throws Exception {
    int port;
    try (var s = new java.net.ServerSocket(0)) {
      port = s.getLocalPort();
    }
    try (NodeHarness h = call(at("http://127.0.0.1:" + port + "/mcp", "auto"), "weather", 5)) {
      assertThat(org.assertj.core.api.Assertions.catchThrowable(() -> h.options("tool")).getMessage())
          .startsWith("Could not reach the MCP server 'remote' at 127.0.0.1:" + port + ": the connection was refused")
          .doesNotContain("Exception");
    }
  }

  @Test
  void simulatingIsSafeBecauseItOnlyListsTheToolsAndNeverCallsOne() {
    assertThat(McpCall.class.getAnnotation(com.modcron.node.NodeType.class).simulateSafe()).isTrue();
  }

  @Test
  void theFormListsTheServersTools() {
    try (NodeHarness h = call(at(sdk.modernUrl(), "auto"), "weather", null)) {
      assertThat(h.options("tool")).extracting(com.modcron.node.Choice::value).containsExactly("echo", "weather", "fail", "big", "slow");
    }
  }

  // ---------------------------------------------------------------- this plugin's own endpoint

  @Test
  void callsAToolOfThisPluginsOwnEndpointWithItsKey() throws Exception {
    TestEndpoint endpoint = new TestEndpoint();
    var weather =
        endpoint.deploy(tool("weather", null, input("city", "string", true)),
            a -> message("{\"forecast\":\"rain in " + a.get("city").stringValue() + "\"}"));
    try (HttpFront front = new HttpFront(new McpServer(endpoint))) {
      for (String protocol : List.of("auto", "initialize")) {
        try (NodeHarness h = call(new RemoteServer(front.url(), TestEndpoint.KEY, null, protocol), "weather", null)) {
          h.send("{\"city\":\"Hull\"}");
          Message out = h.next("out");
          assertThat(out.payload().at("/structuredContent/forecast").asString()).as(protocol).isEqualTo("rain in Hull");
        }
      }
      assertThat(weather.calls.get()).isEqualTo(2);
      try (NodeHarness h = call(new RemoteServer(front.url(), "not-the-key", null, "auto"), "weather", null)) {
        h.send("{\"city\":\"Hull\"}");
        String words = h.nextError().error().what();
        assertThat(words).contains("refused the key (401)").doesNotContain("not-the-key");
      }
    }
  }

  @Test
  void bothWaysAtOnceAnAgentCallsOurToolWhoseFlowCallsTheSdksServer() throws Exception {
    // an agent (the SDK's client) -> this plugin's endpoint -> the tool's flow: MCP Call -> the SDK's server
    try (NodeHarness relay = call(at(sdk.modernUrl(), "auto"), "weather", null)) {
      TestEndpoint endpoint = new TestEndpoint();
      endpoint.deploy(
          tool("forecast", null, input("city", "string", true)),
          a -> {
            relay.send(a.toString());
            Message out = relay.next("out", Duration.ofSeconds(20));
            return message(out.payload().toString());
          });
      try (HttpFront front = new HttpFront(new McpServer(endpoint))) {
        var agent =
            McpClient.sync(
                    HttpClientMcpTransport.builder(front.url())
                        .requestCustomizer(
                            McpHttpRequestCustomizer.fromSync(
                                (r, headers, c) -> headers.set("Authorization", "Bearer " + TestEndpoint.KEY)))
                        .build())
                .build();
        CallToolResult r = agent.tool("forecast").arguments(Map.of("city", "Bath")).call();
        assertThat(r.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(((TextContent) r.content().getFirst()).text()).contains("Sunny in Bath");
        assertThat(r.structuredContent().toString()).contains("temp");
      }
    }
  }

  @Test
  void aNodeWithNoServiceChosenGetsOneLineAboutItFromTheDraftCheck() {
    Throwable refused =
        org.assertj.core.api.Assertions.catchThrowable(
            () -> NodeHarness.of(McpCall.class).config(Map.of("server", "", "tool", "t")).start());
    String said = String.valueOf(refused == null ? null : refused.getMessage());
    // the server's own line only: the node adds no second "Choose … service" of its own
    assertThat(said.split("Choose an? ", -1)).as("said once: " + said).hasSize(2);
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.KitHttp;
import com.modcron.node.HeldCaller;
import com.modcron.node.Member;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.testing.NodeHarness;
import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * An agent (the official SDK's client) calling remote tools through an MCP Bridge and the flow
 * a user builds: MCP Bridge → (a node that changes the arguments, or refuses) → MCP Call with the tool
 * from the message → the bridge's reply connector. The endpoint is this plugin's protocol code; the
 * flow is the real MCP Call and MCP Error nodes, run by the test harness, with the nodes between
 * them as functions; the remote server is the fixed-key stand-in.
 */
class BridgeFlowTest {
  StandInRemote remote;
  TestEndpoint endpoint;
  HttpFront front;
  McpSyncClient agent;
  NodeHarness mcpCall;
  NodeHarness mcpError;

  @BeforeEach
  void start() throws Exception {
    remote = new StandInRemote();
    endpoint = new TestEndpoint();
    front = new HttpFront(new McpServer(endpoint));
    agent = io.modelcontextprotocol.modern.client.McpClient.sync(HttpClientMcpTransport.builder(front.url())
            .requestCustomizer(McpHttpRequestCustomizer.fromSync(
                (request, headers, context) -> headers.set("Authorization", "Bearer " + TestEndpoint.KEY)))
            .build())
        .clientInfo(Implementation.builder("test-agent", "1.0").build())
        .build();
    mcpCall = NodeHarness.of(McpCall.class)
        .service("broker", remote.modern())
        .config(Map.of("server", "broker", "toolFrom", "message", "waitSeconds", 10))
        .start();
    mcpError = NodeHarness.of(McpError.class).start();
  }

  @AfterEach
  void stop() throws Exception {
    front.close();
    mcpCall.close();
    mcpError.close();
    remote.close();
  }

  /** The remote list, read as the bridge reads it. */
  static McpClient.Tools read(RemoteServer server) throws NodeError {
    KitHttp http = KitHttp.builder(java.net.http.HttpClient.newBuilder(), McpClient.origin(server))
        .service("the stand-in").timeout(Duration.ofSeconds(5)).maxTries(1).waits(Thread::sleep)
        .secret(server.key()).build();
    try (McpClient c = new McpClient(http, http, server, NodeMemory.UNCOUNTED)) {
      return c.tools(c.era());
    }
  }

  /**
   * Deploys a bridge: its list read now, and each call run through {@code between} (null: refused
   * there, as a node that fails) and then MCP Call, whose out goes to the reply connector and whose
   * error output goes through MCP Error (or straight, with {@code errorStraight}).
   */
  void bridge(String prefix, List<String> ticked, UnaryOperator<JsonNode> between, boolean errorStraight) throws Exception {
    bridge(prefix, ticked, between, errorStraight ? m -> m : null);
  }

  /** As above; {@code afterError} is the node on MCP Call's error output (null: MCP Error). */
  void bridge(String prefix, List<String> ticked, UnaryOperator<JsonNode> between, UnaryOperator<Message> afterError) throws Exception {
    McpBridge.Config config = new McpBridge.Config("home", "broker", ticked, prefix, 20, null);
    JsonNode shown = new McpBridge().shown(config);
    String id = "bridge-" + prefix;
    BridgeTools.Listing listing = McpBridge.listingOf(config, read(remote.modern()), Instant.now());
    FlowMember member = new FlowMember(id, shown, between, afterError);
    BridgeTools.claim("ns", id, member, listing);
    endpoint.bridges = () -> BridgedTool.of(member, shown, BridgeTools.get("ns", id));
  }

  /** The bridge node as the endpoint sees it, with the flow after it. */
  final class FlowMember implements Member {
    final String id;
    final JsonNode shown;
    final UnaryOperator<JsonNode> between;
    final UnaryOperator<Message> afterError;

    FlowMember(String id, JsonNode shown, UnaryOperator<JsonNode> between, UnaryOperator<Message> afterError) {
      this.id = id;
      this.shown = shown;
      this.between = between;
      this.afterError = afterError;
    }

    @Override
    public void serve(JsonNode request, Duration deadline, HeldCaller caller) {
      // the message the bridge makes: the arguments, and the tags of its contract
      Set<String> tags = new LinkedHashSet<>(List.of(
          McpBridge.TAG_TOOL + request.path("tool").asString(),
          McpBridge.TAG_NAME + request.path("name").asString(),
          McpBridge.TAG_SERVER + "broker"));
      Thread.ofVirtual().start(() -> {
        try {
          caller.answer(flow(request.get("arguments"), tags));
        } catch (Exception e) {
          caller.gone(String.valueOf(e));
        }
      });
    }

    private Message flow(JsonNode arguments, Set<String> tags) {
      JsonNode changed = between.apply(arguments.deepCopy());
      if (changed == null) { // the node between refuses: its error output goes through MCP Error
        mcpError.send(mcpError.message("{}"));
        return mcpError.next("out");
      }
      mcpCall.send(changed, tags, null);
      long end = System.nanoTime() + Duration.ofSeconds(30).toNanos(); // a hang bound
      while (System.nanoTime() < end) {
        Message out = mcpCall.poll("out", Duration.ofMillis(20));
        if (out != null) return out;
        Message failed = mcpCall.poll("error", Duration.ofMillis(20));
        if (failed != null) {
          if (afterError != null) return afterError.apply(failed);
          mcpError.send(failed);
          return mcpError.next("out");
        }
      }
      throw new AssertionError("MCP Call gave nothing in 30 s");
    }

    @Override
    public String nodeId() {
      return id;
    }

    @Override
    public String name() {
      return "Broker bridge";
    }

    @Override
    public String namespaceId() {
      return "ns";
    }

    @Override
    public String flowName() {
      return "Bridge";
    }

    @Override
    public String type() {
      return "mcp-bridge";
    }

    @Override
    public boolean enabled() {
      return true;
    }

    @Override
    public JsonNode shown() {
      return shown;
    }
  }

  static String text(CallToolResult r) {
    return ((TextContent) r.content().getFirst()).text();
  }

  @Test
  void wiredStraightToMcpCallTheAgentGetsTheRemoteToolsResultAsItIs() throws Exception {
    bridge("broker_", List.of("get_quote", "get_chart"), a -> a, false);
    List<Tool> tools = agent.listTools().list().tools();
    assertThat(tools).extracting(Tool::name).containsExactly("broker_get_chart", "broker_get_quote");
    assertThat(tools.get(1).annotations().readOnlyHint()).isTrue();

    CallToolResult quote = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
    assertThat(quote.isError()).isNotEqualTo(Boolean.TRUE);
    assertThat(text(quote)).isEqualTo("Quote AAPL: 101.5");
    assertThat(quote.structuredContent()).isEqualTo(Map.of("symbol", "AAPL", "price", 101.5));
    assertThat(remote.called).containsExactly("get_quote"); // the remote got its own name

    CallToolResult chart = agent.tool("broker_get_chart").call();
    ImageContent image = (ImageContent) chart.content().getFirst();
    assertThat(image.data()).isEqualTo(StandInRemote.PNG);
    assertThat(image.mimeType()).isEqualTo("image/png");
  }

  @Test
  void aRemoteToolErrorWiredStraightToTheReplyIsTheRemoteToolsOwnError() throws Exception {
    bridge("broker_", List.of("place_order"), a -> a, true);
    CallToolResult r = agent.tool("broker_place_order").arguments(Map.of("symbol", "NONE", "quantity", 1)).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).isEqualTo("No such symbol: NONE");
  }

  @Test
  void aNodeBetweenThatChangesAnArgumentIsWhatTheRemoteServerGets() throws Exception {
    bridge("broker_", List.of("place_order"), a -> {
      ((ObjectNode) a).put("quantity", Math.min(a.path("quantity").asInt(), 5)); // at most 5 at once
      return a;
    }, false);
    CallToolResult r = agent.tool("broker_place_order").arguments(Map.of("symbol", "AAPL", "quantity", 500)).call();
    assertThat(text(r)).isEqualTo("Ordered 5 AAPL");
    assertThat(remote.arguments.getFirst()).isEqualTo(Map.of("symbol", "AAPL", "quantity", 5));
  }

  @Test
  void aNodeBetweenThatRefusesGivesTheAgentWordsAndTheRemoteServerIsNotCalled() throws Exception {
    bridge("broker_", List.of("place_order"), a -> null, false);
    CallToolResult r = agent.tool("broker_place_order").arguments(Map.of("symbol", "AAPL", "quantity", 1)).call();
    assertThat(r.isError()).isTrue();
    assertThat(remote.calls.get()).isZero();
  }

  @Test
  void aFailureOfMcpCallWiredStraightToTheReplyIsAToolErrorInItsWordsNeverTheArgumentsEchoed() throws Exception {
    bridge("broker_", List.of("get_quote"), a -> a, true);
    remote.close(); // the remote server stops after the list was read
    CallToolResult r = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).startsWith("MCP Call failed: ").doesNotContain("AAPL\"");
  }

  @Test
  void aNodeAfterAFailedCallMayAnswerForItWithATextOrAToolResult() throws Exception {
    // the error record stays on the message through every later node: the answer made after it counts
    bridge("broker_", List.of("get_quote"), a -> a,
        failed -> failed.withPayload(Protocol.JSON.readTree("\"The last known price of AAPL is 99.\"")));
    remote.refusing = true; // MCP Call fails: the server no longer takes the key
    CallToolResult text = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
    assertThat(text.isError()).isNotEqualTo(Boolean.TRUE);
    assertThat(text(text)).isEqualTo("The last known price of AAPL is 99.");

    remote.refusing = false; // the bridge reads its list
    bridge("broker_", List.of("get_quote"), a -> a, failed -> failed.withPayload(Protocol.JSON.readTree(
        "{\"content\":[{\"type\":\"text\",\"text\":\"Closed for the night.\"}]}")));
    remote.refusing = true;
    CallToolResult result = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
    assertThat(result.isError()).isNotEqualTo(Boolean.TRUE);
    assertThat(text(result)).isEqualTo("Closed for the night.");
  }

  @Test
  void aReplyFromAnErrorOutputWithNoPayloadIsAToolErrorNotAnEmptyAnswer() throws Exception {
    bridge("broker_", List.of("get_quote"), a -> a,
        failed -> failed.withPayload(tools.jackson.databind.node.NullNode.getInstance()));
    remote.refusing = true;
    CallToolResult r = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).startsWith("MCP Call failed: ");
  }

  @Test
  void argumentsThatDoNotFitAreRefusedAtTheBridgeBeforeTheFlow() throws Exception {
    bridge("broker_", List.of("place_order"), a -> a, false);
    CallToolResult r = agent.tool("broker_place_order").arguments(Map.of("symbol", "AAPL", "quantity", 0)).call();
    assertThat(r.isError()).isTrue();
    assertThat(text(r)).contains("arguments.quantity must be at least 1");
    assertThat(remote.calls.get()).isZero();
  }
}

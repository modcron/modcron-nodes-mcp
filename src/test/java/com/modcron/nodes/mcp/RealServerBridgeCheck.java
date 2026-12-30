// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.client.McpSyncClient;
import io.modelcontextprotocol.modern.client.transport.HttpClientMcpTransport;
import io.modelcontextprotocol.modern.client.transport.McpHttpRequestCustomizer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * The MCP Bridge on a real Modcron server, run on request: {@code -Dmodcron.real-server=<folder>}
 * names a prebuilt server's folder (its {@code modcron-server.jar}, {@code ui/} and {@code
 * plugins/}, with the standard nodes), and the plugin jar built beside this test ({@code mvn package}
 * first) is installed in it. A server with a 512 MB heap runs the usual flow: MCP Bridge → JS Function
 * (caps the quantity, refuses one symbol) → MCP Call (tool from the message) → the bridge's reply
 * connector, with errors through MCP Error, and an MCP Tool beside it on the same endpoint; the
 * agent is the official SDK's client, the remote server the fixed-key stand-in.
 *
 * <p>It also proves what the bridge relies on by design: the endpoint (a service) and its MCP
 * Bridge members (nodes) are this plugin's own classes, loaded once, so the list a bridge node reads
 * is the list its endpoint offers. If the server ever loaded them apart, the endpoint would offer
 * none of the bridge's tools and the first assertion fails.
 */
@EnabledIfSystemProperty(named = "modcron.real-server", matches = ".+")
class RealServerBridgeCheck {
  static final String ENDPOINT_KEY = "real-server-endpoint-key-not-a-secret";
  static final HttpClient HTTP =
      HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build();

  static final String JS =
      "if (message.payload.symbol === 'BAN') throw new Error('BAN may not be traded from here');\n"
          + "if (message.payload.quantity > 5) message.payload.quantity = 5;\n"
          + "return message;";

  record Server(Process process, String api, String key, int flowsPort) implements AutoCloseable {
    @Override
    public void close() throws Exception {
      process.destroy();
      if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly().waitFor();
    }
  }

  static Server start(Path folder, Path data) throws Exception {
    Path prebuilt = Path.of(System.getProperty("modcron.real-server"));
    Path plugins = folder.resolve("plugins");
    if (!Files.isDirectory(plugins)) {
      Files.createDirectories(plugins);
      Files.copy(prebuilt.resolve("plugins/modcron-nodes-standard.jar"), plugins.resolve("modcron-nodes-standard.jar"));
      Path jar;
      try (var jars = Files.list(Path.of("target"))) {
        jar = jars.filter(p -> p.getFileName().toString().matches("modcron-nodes-mcp-[0-9.]+(-SNAPSHOT)?\\.jar")).findFirst()
            .orElseThrow(() -> new AssertionError("Build the plugin jar first: mvn package -DskipTests"));
      }
      Files.copy(jar, plugins.resolve("modcron-nodes-mcp.jar"), StandardCopyOption.REPLACE_EXISTING);
    }
    int api = McpBridgeTest.freePort();
    int flows = McpBridgeTest.freePort();
    ProcessBuilder pb = new ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-Xmx512m", "-XX:+ExitOnOutOfMemoryError",
        "-jar", prebuilt.resolve("modcron-server.jar").toString(),
        "--modcron.data-dir=" + data, "--modcron.ui-dir=" + prebuilt.resolve("ui"),
        "--modcron.plugins.bundled-dir=" + plugins, "--server.port=" + api,
        "--modcron.flow-listener-port=" + flows, "--modcron.installation-statistics.never=true");
    pb.environment().put("MODCRON_PLUGINS_DOWNLOADS", "false");
    pb.environment().put("MODCRON_INSTALLATION_STATISTICS_NEVER", "true");
    Path log = Path.of("target", "real-server-" + System.nanoTime() + ".log").toAbsolutePath();
    pb.redirectErrorStream(true).redirectOutput(log.toFile());
    Process p = pb.start();
    String base = "http://127.0.0.1:" + api;
    long end = System.nanoTime() + Duration.ofSeconds(90).toNanos(); // a hang bound for the start
    String last = "nothing";
    while (true) {
      try {
        HttpResponse<String> r = HTTP.send(HttpRequest.newBuilder(URI.create(base + "/api/v1/health")).timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() == 200 && r.body().contains("up")) break;
        last = r.statusCode() + " " + r.body();
      } catch (IOException e) {
        last = e.toString(); // not listening yet
      }
      if (System.nanoTime() > end || !p.isAlive()) {
        p.destroyForcibly();
        throw new AssertionError("The server did not start (" + last + ", alive " + p.isAlive() + "); see " + log);
      }
      Thread.sleep(200);
    }
    String key = Files.readString(data.resolve("first-access-key.txt")).strip();
    return new Server(p, base + "/api/v1", key, flows);
  }

  static JsonNode call(Server s, String method, String path, String body) throws Exception {
    HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(s.api() + path))
        .header("Authorization", "Bearer " + s.key()).header("Content-Type", "application/json");
    b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
    HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
    if (r.statusCode() >= 300) throw new AssertionError(method + " " + path + " → " + r.statusCode() + ": " + r.body());
    return r.body().isBlank() ? null : Protocol.JSON.readTree(r.body());
  }

  static String json(Object o) {
    return Protocol.JSON.writeValueAsString(o);
  }

  static Map<String, Object> node(String id, String name, String type, Map<String, Object> config, boolean inbox) {
    Map<String, Object> n = new java.util.HashMap<>(Map.of("id", id, "name", name, "type", type, "config", config));
    if (inbox) n.put("inboxId", id);
    return n;
  }

  static Map<String, Object> wire(String id, String from, String output, String to) {
    return Map.of("id", id, "from", Map.of("nodeId", from, "output", output), "to", Map.of("nodeId", to, "inboxId", to));
  }

  static Map<String, Object> reply(String id, String from, String output, String trigger) {
    return Map.of("id", id, "from", Map.of("nodeId", from, "output", output), "to", Map.of("nodeId", trigger, "input", "reply"));
  }

  static void setUp(Server s, StandInRemote remote) throws Exception {
    call(s, "PUT", "/draft/services/default/home", json(Map.of("type", "mcp-endpoint", "settings",
        Map.of("path", "/mcp/home", "name", "Home", "description", "The house's tools."))));
    call(s, "PUT", "/draft/services/default/broker", json(Map.of("type", "mcp-server", "settings",
        Map.of("url", remote.modernUrl(), "protocol", "auto"))));
    call(s, "PUT", "/services/default/home/secrets/key", json(Map.of("value", ENDPOINT_KEY)));
    call(s, "PUT", "/services/default/broker/secrets/key", json(Map.of("value", StandInRemote.KEY)));
    List<Object> nodes = new ArrayList<>(List.of(
        node("bridge", "Broker", "mcp-bridge", Map.of("endpoint", "home", "server", "broker", "prefix", "broker_",
            "tools", List.of("get_quote", "place_order")), false),
        node("limit", "Limit", "js-function", Map.of("code", JS), true),
        node("call", "Call Broker", "mcp-call", Map.of("server", "broker", "toolFrom", "message"), true),
        node("err", "Tool error", "mcp-error", Map.of(), true),
        node("weather", "Weather", "mcp-tool", Map.of("endpoint", "home", "name", "weather", "description", "The weather."), false),
        node("sunny", "Sunny", "js-function", Map.of("code", "message.payload = 'Sunny'; return message;"), true)));
    Map<String, Object> flow = Map.of(
        "id", "bridge-flow", "namespaceId", "default", "name", "Bridge", "nodes", nodes,
        "connections", List.of(
            wire("c1", "bridge", "out", "limit"), wire("c2", "limit", "out", "call"),
            wire("c3", "limit", "error", "err"), wire("c4", "call", "error", "err"),
            wire("c5", "weather", "out", "sunny")),
        "replyConnections", List.of(
            reply("r1", "call", "out", "bridge"), reply("r2", "err", "out", "bridge"), reply("r3", "sunny", "out", "weather")));
    call(s, "PUT", "/draft/flows/bridge-flow", json(flow));
    JsonNode deployed = call(s, "POST", "/draft/deploy", null);
    assertThat(deployed.path("warnings").toString()).doesNotContain("failed to start");
  }

  static McpSyncClient agent(Server s) {
    return io.modelcontextprotocol.modern.client.McpClient.sync(
            HttpClientMcpTransport.builder("http://127.0.0.1:" + s.flowsPort() + "/hooks/default/mcp/home")
                .requestCustomizer(McpHttpRequestCustomizer.fromSync(
                    (request, headers, context) -> headers.set("Authorization", "Bearer " + ENDPOINT_KEY)))
                .build())
        .clientInfo(Implementation.builder("real-server-agent", "1.0").build())
        .build();
  }

  /** The agent's list, once the bridge has read its server (a hang bound, not a time check). */
  static List<String> listed(McpSyncClient agent, int atLeast) throws InterruptedException {
    long end = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (true) {
      List<String> names = agent.listTools().list().tools().stream().map(Tool::name).toList();
      if (names.size() >= atLeast || System.nanoTime() > end) return names;
      Thread.sleep(100);
    }
  }

  static String text(CallToolResult r) {
    return ((TextContent) r.content().getFirst()).text();
  }

  @Test
  void theUsualFlowOnARealServerAndTheLastListAfterARestartWithTheRemoteDown(@TempDir Path folder) throws Exception {
    Path data = folder.resolve("data");
    StandInRemote remote = new StandInRemote();
    try (Server s = start(folder, data)) {
      setUp(s, remote);
      McpSyncClient agent = agent(s);
      // the endpoint offers what the bridge node read: one table, the plugin's classes loaded once
      assertThat(listed(agent, 3)).containsExactly("broker_get_quote", "broker_place_order", "weather");

      CallToolResult quote = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
      assertThat(text(quote)).isEqualTo("Quote AAPL: 101.5");
      assertThat(quote.structuredContent()).isEqualTo(Map.of("symbol", "AAPL", "price", 101.5));

      CallToolResult capped = agent.tool("broker_place_order").arguments(Map.of("symbol", "AAPL", "quantity", 500)).call();
      assertThat(text(capped)).isEqualTo("Ordered 5 AAPL");
      assertThat(remote.arguments.getLast()).isEqualTo(Map.of("symbol", "AAPL", "quantity", 5));

      int before = remote.calls.get();
      CallToolResult refused = agent.tool("broker_place_order").arguments(Map.of("symbol", "BAN", "quantity", 1)).call();
      assertThat(refused.isError()).isTrue();
      assertThat(text(refused)).contains("Limit failed", "BAN may not be traded from here");
      assertThat(remote.calls.get()).isEqualTo(before);

      CallToolResult remoteError = agent.tool("broker_place_order").arguments(Map.of("symbol", "NONE", "quantity", 1)).call();
      assertThat(remoteError.isError()).isTrue();
      assertThat(text(remoteError)).contains("No such symbol: NONE");

      CallToolResult wrong = agent.tool("broker_place_order").arguments(Map.of("symbol", "AAPL")).call();
      assertThat(text(wrong)).contains("arguments.quantity is required");

      assertThat(text(agent.tool("weather").call())).isEqualTo("Sunny");
    }
    remote.close();
    try (Server s = start(folder, data)) {
      McpSyncClient agent = agent(s);
      assertThat(listed(agent, 3)).containsExactly("broker_get_quote", "broker_place_order", "weather");
      CallToolResult down = agent.tool("broker_get_quote").arguments(Map.of("symbol", "AAPL")).call();
      assertThat(down.isError()).isTrue();
      assertThat(text(down)).contains("Call Broker failed");
    }
  }
}

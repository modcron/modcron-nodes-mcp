// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HttpReply;
import com.modcron.node.HttpRequest;
import com.modcron.node.PendingReply;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Agents at any pace. The endpoint holds nothing of its own for a connection: the listener
 * reads a body before the endpoint sees it and writes the answer after; so a sender at a byte a second, an agent
 * that never reads its answer or one that hangs up costs the endpoint no memory and no thread past
 * its call, and other agents are answered meanwhile.
 */
class ClientPaceRobustnessTest {
  static final String META =
      "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
          + "\"io.modelcontextprotocol/clientCapabilities\":{}}";
  static final String LARGE = "r".repeat(3 << 20);

  TestEndpoint endpoint;
  CountingMemory memory;
  McpServer mcp;
  HttpFront front;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    memory = new CountingMemory();
    endpoint.memory = memory;
    endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    endpoint.deploy(tool("large", null), a -> message("\"" + LARGE + "\""));
    mcp = new McpServer(endpoint);
    front = new HttpFront(mcp);
  }

  @AfterEach
  void stop() {
    front.close();
  }

  static String call(String tool) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool + "\"," + META + "}}";
  }

  static String head(String path, int port, String tool, int length) {
    return "POST " + path + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: Bearer " + TestEndpoint.KEY
        + "\r\nConnection: close\r\nContent-Type: application/json\r\nMCP-Protocol-Version: 2026-07-28\r\nMcp-Method: tools/call\r\nMcp-Name: "
        + tool + "\r\nContent-Length: " + length + "\r\n\r\n";
  }

  String quickCall() throws Exception {
    var r =
        HttpClient.newHttpClient()
            .send(
                java.net.http.HttpRequest.newBuilder(URI.create(front.url()))
                    .header("Authorization", "Bearer " + TestEndpoint.KEY)
                    .header("MCP-Protocol-Version", "2026-07-28")
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "weather")
                    .timeout(Duration.ofSeconds(5))
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(call("weather")))
                    .build(),
                HttpResponse.BodyHandlers.ofString());
    return r.body();
  }

  @Test
  void aSenderAtAByteASecondDoesNotHoldUpOtherAgents() throws Exception {
    int port = front.server.getAddress().getPort();
    byte[] body = call("weather").getBytes(StandardCharsets.UTF_8);
    try (Socket paced = new Socket("127.0.0.1", port)) {
      OutputStream out = paced.getOutputStream();
      out.write(head("/mcp/home", port, "weather", body.length).getBytes(StandardCharsets.US_ASCII));
      for (int i = 0; i < 3; i++) { // three bytes, a second apart
        out.write(body[i]);
        out.flush();
        Thread.sleep(1000);
        assertThat(quickCall()).as("another agent, meanwhile").contains("\"text\":\"ok\"");
        assertThat(memory.held()).as("nothing reserved for a body still arriving").isZero();
      }
      out.write(body, 3, body.length - 3); // the rest: answered as any call
      out.flush();
      paced.setSoTimeout(5000);
      String answer = new String(paced.getInputStream().readNBytes(4096), StandardCharsets.UTF_8);
      assertThat(answer).startsWith("HTTP/1.1 200").contains("\"text\":\"ok\"");
    }
    assertThat(memory.held()).isZero();
  }

  @Test
  void anAgentThatNeverReadsItsAnswerHoldsNoMemoryOfTheEndpoints() throws Exception {
    int port = front.server.getAddress().getPort();
    byte[] body = call("large").getBytes(StandardCharsets.UTF_8);
    try (Socket deaf = new Socket("127.0.0.1", port)) {
      deaf.setReceiveBufferSize(4096);
      OutputStream out = deaf.getOutputStream();
      out.write(head("/mcp/home", port, "large", body.length).getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      out.flush();
      // the 3 MiB answer is handed to the listener, which blocks writing it: the endpoint is done
      long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
      // bounded waits: first for the answer's reservation, then for its giving back
      while (memory.peak() <= 3L << 20 && System.nanoTime() < until) Thread.sleep(20);
      while (memory.held() != 0 && System.nanoTime() < until) Thread.sleep(20);
      assertThat(memory.peak()).as("the answer was reserved while built").isGreaterThan(3L << 20);
      assertThat(memory.held()).as("and given back once handed over, though never read").isZero();
      for (int i = 0; i < 3; i++) {
        assertThat(quickCall()).as("other agents meanwhile").contains("\"text\":\"ok\"");
      }
      assertThat(memory.held()).isZero();
    }
  }

  @Test
  void anAgentThatHangsUpBeforeTheReplyCostsNothingMore() throws Exception {
    CompletableFuture<Void> release = new CompletableFuture<>();
    endpoint.deploy(tool("waits", 5), a -> {
      release.join();
      return message("\"" + LARGE + "\"");
    });
    // at the seam: the listener's pending answer closes when the agent hangs up
    AtomicBoolean open = new AtomicBoolean(true);
    CompletableFuture<HttpReply> sent = new CompletableFuture<>();
    byte[] body = call("waits").getBytes(StandardCharsets.UTF_8);
    mcp.handle(
        new HttpRequest("POST", "/mcp/home", Map.of(),
            Map.of("authorization", List.of("Bearer " + TestEndpoint.KEY), "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/call"), "mcp-name", List.of("waits")),
            "application/json", body, null, null),
        new PendingReply() {
          @Override
          public boolean send(HttpReply reply) {
            return open.get() && sent.complete(reply);
          }

          @Override
          public boolean isOpen() {
            return open.get() && !sent.isDone();
          }
        });
    assertThat(memory.held()).as("the call holds its request while the flow runs").isPositive();
    open.set(false); // the agent hangs up
    release.complete(null); // the flow replies with 3 MiB
    long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (memory.held() != 0 && System.nanoTime() < until) Thread.sleep(20);
    assertThat(memory.held()).isZero();
    assertThat(memory.peak()).as("the 3 MiB result was never built for nobody").isLessThan(1L << 20);
    assertThat(sent).isNotDone();
  }

  @Test
  void anAgentThatSendsHeadersAndNothingElseIsTheListenersMatter() throws Exception {
    int port = front.server.getAddress().getPort();
    try (Socket mute = new Socket("127.0.0.1", port)) {
      mute.getOutputStream().write(head("/mcp/home", port, "weather", 100).getBytes(StandardCharsets.US_ASCII));
      mute.getOutputStream().flush();
      Thread.sleep(500);
      assertThat(quickCall()).contains("\"text\":\"ok\"");
      assertThat(memory.held()).as("nothing reserved for a body that never comes").isZero();
    }
    // the agent hangs up: the endpoint is still whole
    assertThat(quickCall()).contains("\"text\":\"ok\"");
    assertThat(memory.held()).isZero();
  }
}

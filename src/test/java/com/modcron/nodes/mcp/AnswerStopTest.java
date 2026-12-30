// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/**
 * A server's answer is read up to 10 MB, streamed answers included, as the help says, also on a
 * server with memory to spare. The stop is the plugin kit's default, which newer kits do not have:
 * a build on one of those must set it on the node's clients.
 */
class AnswerStopTest {

  private static final int TEN_MB = 10 * 1024 * 1024;

  @ParameterizedTest(name = "{0}, {1} bytes past 10 MB")
  @CsvSource({"declared, 0", "declared, 1", "chunked, 0", "chunked, 1", "stream, 0", "stream, 1"})
  void anAnswerIsReadUpToTenMbAndRefusedPastIt(String shape, int past) throws Exception {
    boolean stream = shape.equals("stream");
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/mcp",
        ex -> {
          try (ex) {
            JsonNode asked = Protocol.JSON.readTree(ex.getRequestBody().readAllBytes());
            boolean list = asked.path("method").asString("").equals("tools/list");
            String head = (stream ? "data: " : "") + "{\"jsonrpc\":\"2.0\",\"id\":" + asked.get("id") + ",\"result\":";
            String tail = "}" + (stream ? "\n\n" : "");
            String result = "{\"tools\":[{\"name\":\"big\",\"inputSchema\":{\"type\":\"object\"}}]}";
            if (!list) {
              String open = "{\"content\":[{\"type\":\"text\",\"text\":\"";
              String close = "\"}]}";
              int fill = TEN_MB + past - head.length() - open.length() - close.length() - tail.length();
              result = open + "b".repeat(fill) + close;
            }
            byte[] body = (head + result + tail).getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", stream ? "text/event-stream" : "application/json");
            // 0: sent in chunks, with no length
            ex.sendResponseHeaders(200, shape.equals("declared") ? body.length : 0);
            try (OutputStream out = ex.getResponseBody()) {
              out.write(body);
            }
          } catch (IOException stoppedReading) {
            // the node gave the answer up part way
          }
        });
    server.start();
    try (NodeHarness h =
        NodeHarness.of(McpCall.class)
            .service(
                "remote",
                new RemoteServer(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", null, null, "2026-07-28"))
            .config(Map.of("server", "remote", "tool", "big"))
            .start()) {
      h.send("{}");
      if (past == 0) {
        assertThat(h.next("out").payload().path("text").asString()).startsWith("bbb");
      } else {
        assertThat(h.nextError().error().what())
            .contains("may have been carried out", "larger than 10 MB, the most this node reads");
      }
    } finally {
      server.stop(0);
    }
  }
}

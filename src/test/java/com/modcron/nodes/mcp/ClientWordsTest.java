// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.testing.NodeHarness;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

/**
 * What MCP Call's clients say and how often they send, whichever way they are made: the key never
 * shows in the words, also when a server quotes it back bare in its error answer, and a request
 * that only reads is sent again after a gateway error while the tool is called once.
 */
class ClientWordsTest {
  static final String KEY = "a-key-the-server-quotes-back";

  /** A server that answers every request with an error quoting the bare key it was sent. */
  static HttpServer quoting(String shape) throws IOException {
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/mcp",
        ex -> {
          try (ex) {
            JsonNode asked = Protocol.JSON.readTree(ex.getRequestBody().readAllBytes());
            String auth = ex.getRequestHeaders().getFirst("Authorization");
            String bare = auth == null ? "" : auth.substring("Bearer ".length());
            byte[] body;
            int status;
            if (shape.equals("json-rpc")) {
              status = 400;
              ex.getResponseHeaders().add("Content-Type", "application/json");
              body = ("{\"jsonrpc\":\"2.0\",\"id\":" + asked.get("id")
                      + ",\"error\":{\"code\":-32602,\"message\":\"no tools for key " + bare + "\"}}")
                  .getBytes(StandardCharsets.UTF_8);
            } else {
              status = 500;
              ex.getResponseHeaders().add("Content-Type", "text/plain");
              body = ("internal error for key " + bare).getBytes(StandardCharsets.UTF_8);
            }
            ex.sendResponseHeaders(status, body.length);
            try (OutputStream out = ex.getResponseBody()) {
              out.write(body);
            }
          }
        });
    server.start();
    return server;
  }

  static String url(HttpServer s) {
    return "http://127.0.0.1:" + s.getAddress().getPort() + "/mcp";
  }

  static NodeHarness call(String url, String key) {
    return NodeHarness.of(McpCall.class)
        .service("remote", new RemoteServer(url, key, null, "2026-07-28"))
        .config(Map.of("server", "remote", "tool", "weather"))
        .start();
  }

  @ParameterizedTest(name = "{0} answer, key saved as [{1}]")
  @CsvSource(
      value = {"json-rpc|" + KEY, "text|" + KEY, "json-rpc| " + KEY + " ", "text| " + KEY + " "},
      delimiter = '|',
      ignoreLeadingAndTrailingWhitespace = false)
  void aKeyQuotedBackBareIsNotInTheNodesWords(String shape, String key) throws Exception {
    HttpServer server = quoting(shape);
    try (NodeHarness h = call(url(server), key)) {
      h.send("{}");
      String words = h.nextError().error().what();
      assertThat(words).contains("MCP server").doesNotContain(KEY);
      assertThat(String.join("\n", h.log())).doesNotContain(KEY);
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest(name = "{0} answer, key saved as [{1}]")
  @CsvSource(
      value = {"json-rpc|" + KEY, "text|" + KEY, "json-rpc| " + KEY + " ", "text| " + KEY + " "},
      delimiter = '|',
      ignoreLeadingAndTrailingWhitespace = false)
  void aKeyQuotedBackBareIsNotInTheFormsWords(String shape, String key) throws Exception {
    HttpServer server = quoting(shape);
    try (NodeHarness h = call(url(server), key)) {
      assertThatThrownBy(() -> h.options("tool"))
          .hasMessageContaining("MCP server")
          .message()
          .doesNotContain(KEY);
    } finally {
      server.stop(0);
    }
  }

  @ParameterizedTest(name = "{0}")
  @CsvSource({"503", "502"})
  void aListAnsweredWithAGatewayErrorIsSentAgainAndTheToolIsCalledOnce(int status) throws Exception {
    AtomicInteger lists = new AtomicInteger();
    AtomicInteger calls = new AtomicInteger();
    HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext(
        "/mcp",
        ex -> {
          try (ex) {
            JsonNode asked = Protocol.JSON.readTree(ex.getRequestBody().readAllBytes());
            String method = asked.path("method").asString("");
            if (method.equals("tools/list") && lists.incrementAndGet() == 1) {
              ex.getResponseHeaders().add("Retry-After", "0");
              ex.sendResponseHeaders(status, -1);
              return;
            }
            String result =
                method.equals("tools/list")
                    ? "{\"tools\":[{\"name\":\"weather\",\"inputSchema\":{\"type\":\"object\"}}]}"
                    : "{\"content\":[{\"type\":\"text\",\"text\":\"call " + calls.incrementAndGet() + "\"}]}";
            reply(ex, "{\"jsonrpc\":\"2.0\",\"id\":" + asked.get("id") + ",\"result\":" + result + "}");
          }
        });
    server.start();
    try (NodeHarness h = call(url(server), KEY)) {
      h.send("{}");
      assertThat(h.next("out").payload().path("text").asString()).isEqualTo("call 1");
      assertThat(lists.get()).isEqualTo(2);
      assertThat(calls.get()).isEqualTo(1);
    } finally {
      server.stop(0);
    }
  }

  static void reply(HttpExchange ex, String json) throws IOException {
    byte[] body = json.getBytes(StandardCharsets.UTF_8);
    ex.getResponseHeaders().add("Content-Type", "application/json");
    ex.sendResponseHeaders(200, body.length);
    try (OutputStream out = ex.getResponseBody()) {
      out.write(body);
    }
  }
}

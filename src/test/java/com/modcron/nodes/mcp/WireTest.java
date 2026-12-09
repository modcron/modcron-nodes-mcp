// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The endpoint's answers on the wire, request by request, for what the SDKs do not send. */
class WireTest {
  static final HttpClient HTTP = HttpClient.newHttpClient();
  TestEndpoint endpoint;
  HttpFront front;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    endpoint.settings = TestEndpoint.settings(60, List.of("https://app.example.com"));
    front = new HttpFront(new McpServer(endpoint));
  }

  @AfterEach
  void stop() {
    front.close();
  }

  static String modern(String method, String params) {
    String meta =
        "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}";
    return "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"" + method + "\",\"params\":{"
        + (params.isEmpty() ? meta : params + "," + meta) + "}}";
  }

  HttpRequest.Builder post(String body) {
    return HttpRequest.newBuilder(URI.create(front.url()))
        .header("Content-Type", "application/json")
        .header("Accept", "application/json, text/event-stream")
        .header("Authorization", "Bearer " + TestEndpoint.KEY)
        .POST(HttpRequest.BodyPublishers.ofString(body));
  }

  HttpRequest.Builder modernPost(String method, String params) {
    return post(modern(method, params)).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", method);
  }

  static HttpResponse<String> send(HttpRequest.Builder b) throws Exception {
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  static JsonNode json(HttpResponse<String> r) {
    return Protocol.JSON.readTree(r.body());
  }

  @Test
  void aMissingOrWrongKeyIs401WithoutAnOAuthChallenge() throws Exception {
    var wrong = send(post(modern("tools/list", "")).setHeader("Authorization", "Bearer nope"));
    assertThat(wrong.statusCode()).isEqualTo(401);
    assertThat(wrong.headers().firstValue("WWW-Authenticate")).isEmpty();
    assertThat(json(wrong).at("/error/message").asString()).contains("Authorization: Bearer");
    assertThat(wrong.body()).doesNotContain(TestEndpoint.KEY);
    var none =
        send(
            HttpRequest.newBuilder(URI.create(front.url()))
                .POST(HttpRequest.BodyPublishers.ofString(modern("tools/list", ""))));
    assertThat(none.statusCode()).isEqualTo(401);
  }

  @Test
  void aBrowserPageNotAllowedIs403AndAnAllowedOneGoesThrough() throws Exception {
    var evil = send(modernPost("tools/list", "").header("Origin", "https://evil.example"));
    assertThat(evil.statusCode()).isEqualTo(403);
    var app = send(modernPost("tools/list", "").header("Origin", "https://app.example.com"));
    assertThat(app.statusCode()).isEqualTo(200);
  }

  @Test
  void getAndDeleteAre405() throws Exception {
    var get =
        send(
            HttpRequest.newBuilder(URI.create(front.url()))
                .header("Authorization", "Bearer " + TestEndpoint.KEY)
                .header("Accept", "text/event-stream")
                .GET());
    assertThat(get.statusCode()).isEqualTo(405);
    assertThat(get.headers().firstValue("Allow")).contains("POST");
    var delete =
        send(
            HttpRequest.newBuilder(URI.create(front.url()))
                .header("Authorization", "Bearer " + TestEndpoint.KEY)
                .DELETE());
    assertThat(delete.statusCode()).isEqualTo(405);
  }

  @Test
  void anUnsupportedVersionIs400ListingTheSupportedOnes() throws Exception {
    String body = modern("tools/list", "").replace("2026-07-28", "2099-01-01");
    var r = send(post(body).header("MCP-Protocol-Version", "2099-01-01").header("Mcp-Method", "tools/list"));
    assertThat(r.statusCode()).isEqualTo(400);
    assertThat(json(r).at("/error/code").asInt()).isEqualTo(-32022);
    assertThat(json(r).at("/error/data/supported").toString()).contains("2026-07-28", "2025-11-25");
    assertThat(json(r).at("/error/data/requested").asString()).isEqualTo("2099-01-01");
    assertThat(json(r).at("/id").asInt()).isEqualTo(7);
  }

  @Test
  void headersThatDoNotMatchTheBodyAre400HeaderMismatch() throws Exception {
    endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    var noVersion = send(post(modern("tools/list", "")).header("Mcp-Method", "tools/list"));
    assertThat(noVersion.statusCode()).isEqualTo(400);
    assertThat(json(noVersion).at("/error/code").asInt()).isEqualTo(-32020);

    var otherMethod = send(post(modern("tools/list", "")).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", "tools/call"));
    assertThat(json(otherMethod).at("/error/code").asInt()).isEqualTo(-32020);

    var noName = send(modernPost("tools/call", "\"name\":\"weather\""));
    assertThat(noName.statusCode()).isEqualTo(400);
    assertThat(json(noName).at("/error/code").asInt()).isEqualTo(-32020);

    var otherName = send(modernPost("tools/call", "\"name\":\"weather\"").header("Mcp-Name", "alarm"));
    assertThat(json(otherName).at("/error/code").asInt()).isEqualTo(-32020);

    String encoded = "=?base64?" + Base64.getEncoder().encodeToString("weather".getBytes(StandardCharsets.UTF_8)) + "?=";
    var base64Name = send(modernPost("tools/call", "\"name\":\"weather\"").header("Mcp-Name", encoded));
    assertThat(base64Name.statusCode()).isEqualTo(200);
    assertThat(json(base64Name).at("/result/content/0/text").asString()).isEqualTo("ok");
  }

  @Test
  void aStatelessRequestWithoutItsMetaIs400InvalidParams() throws Exception {
    String noCapabilities =
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":"
            + "{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}}}";
    var r = send(post(noCapabilities).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", "tools/list"));
    assertThat(r.statusCode()).isEqualTo(400);
    assertThat(json(r).at("/error/code").asInt()).isEqualTo(-32602);

    String noMeta = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{}}";
    var s = send(post(noMeta).header("MCP-Protocol-Version", "2026-07-28").header("Mcp-Method", "tools/list"));
    assertThat(s.statusCode()).isEqualTo(400);
    assertThat(json(s).at("/error/code").asInt()).isEqualTo(-32602);
  }

  @Test
  void anUnknownToolIs400InvalidParamsInTheStatelessRevision() throws Exception {
    var r = send(modernPost("tools/call", "\"name\":\"nope\"").header("Mcp-Name", "nope"));
    assertThat(r.statusCode()).isEqualTo(400);
    assertThat(json(r).at("/error/code").asInt()).isEqualTo(-32602);
    assertThat(json(r).at("/error/message").asString()).contains("Unknown tool: nope");
  }

  @Test
  void anErrorWithoutARequestIdCarriesIdNull() throws Exception {
    var garbage = send(post("{not json"));
    assertThat(json(garbage).has("id")).isTrue();
    assertThat(json(garbage).get("id").isNull()).isTrue();
  }

  @Test
  void aKeyStoredWithATrailingNewlineStillMatches() throws Exception {
    endpoint.settings =
        new McpEndpoint("/mcp/home", null, "Home", "d", TestEndpoint.KEY + "\n", List.of(), 60);
    assertThat(send(modernPost("tools/list", "")).statusCode()).isEqualTo(200);
  }

  @Test
  void argumentsRefusedDoNotUseUpTheCallsPerMinute() throws Exception {
    endpoint.settings = TestEndpoint.settings(1, List.of());
    front.close();
    front = new HttpFront(new McpServer(endpoint));
    endpoint.deploy(TestEndpoint.tool("weather", null, TestEndpoint.input("city", "string", true)), a -> message("\"ok\""));
    for (int i = 0; i < 3; i++) {
      var wrong = json(send(modernPost("tools/call", "\"name\":\"weather\",\"arguments\":{}").header("Mcp-Name", "weather")));
      assertThat(wrong.at("/result/content/0/text").asString()).contains("'city' is required");
    }
    var right = json(send(modernPost("tools/call", "\"name\":\"weather\",\"arguments\":{\"city\":\"Leeds\"}").header("Mcp-Name", "weather")));
    assertThat(right.at("/result/content/0/text").asString()).isEqualTo("ok");
  }

  @Test
  void aCallTheNodeRefusesOtherwiseGivesItsMemoryBack() throws Exception {
    var weather = endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    weather.throwing = new IllegalStateException("no reply connector");
    long[] held = {0};
    endpoint.memory =
        new com.modcron.node.NodeMemory() {
          @Override
          public com.modcron.node.MemoryLease reserve(long bytes) {
            synchronized (held) {
              held[0] += bytes;
            }
            return new com.modcron.node.MemoryLease() {
              boolean closed;

              @Override
              public long bytes() {
                return bytes;
              }

              @Override
              public void grow(long more) {}

              @Override
              public com.modcron.node.Attachment attachment(String n, String t, byte[] b) {
                throw new UnsupportedOperationException();
              }

              @Override
              public void close() {
                synchronized (held) {
                  if (!closed) held[0] -= bytes;
                  closed = true;
                }
              }
            };
          }

          @Override
          public com.modcron.node.MemoryLease reserve(long bytes, java.time.Duration wait) {
            return reserve(bytes);
          }
        };
    var r = send(modernPost("tools/call", "\"name\":\"weather\"").header("Mcp-Name", "weather"));
    assertThat(r.statusCode()).isEqualTo(500);
    assertThat(json(r).at("/error/message").asString()).contains("failed to answer");
    assertThat(held[0]).isZero();
  }

  @Test
  void anUnknownMethodIs404MethodNotFound() throws Exception {
    var r = send(modernPost("prompts/list", ""));
    assertThat(r.statusCode()).isEqualTo(404);
    assertThat(json(r).at("/error/code").asInt()).isEqualTo(-32601);
  }

  @Test
  void resultsCarryWhatTheStatelessRevisionAsks() throws Exception {
    endpoint.deploy(tool("weather", null), a -> null);
    JsonNode list = json(send(modernPost("tools/list", "")));
    assertThat(list.at("/result/resultType").asString()).isEqualTo("complete");
    assertThat(list.at("/result/ttlMs").asInt()).isZero();
    assertThat(list.at("/result/cacheScope").asString()).isEqualTo("private");
    assertThat(list.at("/result/_meta/io.modelcontextprotocol~1serverInfo/name").asString()).isEqualTo("Home");
    assertThat(list.at("/result/tools/0/inputSchema/type").asString()).isEqualTo("object");
  }

  @Test
  void notificationsAreAcceptedAndBatchesAndNonJsonRefused() throws Exception {
    var note = send(post("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"));
    assertThat(note.statusCode()).isEqualTo(202);
    assertThat(note.body()).isEmpty();
    var batch = send(post("[" + modern("tools/list", "") + "]"));
    assertThat(batch.statusCode()).isEqualTo(400);
    assertThat(json(batch).at("/error/code").asInt()).isEqualTo(-32600);
    var garbage = send(post("{not json"));
    assertThat(garbage.statusCode()).isEqualTo(400);
    assertThat(json(garbage).at("/error/code").asInt()).isEqualTo(-32700);
  }

  @Test
  void initializeMintsNoSessionAndALegacyRequestWithoutAVersionHeaderIsAnswered() throws Exception {
    var init =
        send(
            post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2025-06-18\","
                + "\"capabilities\":{},\"clientInfo\":{\"name\":\"old\",\"version\":\"1\"}}}"));
    assertThat(init.statusCode()).isEqualTo(200);
    assertThat(init.headers().firstValue("Mcp-Session-Id")).isEmpty();
    assertThat(json(init).at("/result/protocolVersion").asString()).isEqualTo("2025-06-18");
    assertThat(json(init).at("/result/capabilities/tools/listChanged").asBoolean()).isFalse();

    var unknownAsked =
        send(post("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{\"protocolVersion\":\"2030-01-01\"}}"));
    assertThat(json(unknownAsked).at("/result/protocolVersion").asString()).isEqualTo("2025-11-25");

    endpoint.deploy(tool("weather", null), a -> null);
    var list =
        send(post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").header("Mcp-Session-Id", "whatever"));
    assertThat(list.statusCode()).isEqualTo(200);
    assertThat(json(list).at("/result/tools/0/name").asString()).isEqualTo("weather");
    assertThat(json(list).at("/result/resultType").isMissingNode()).isTrue();
  }

  @Test
  void aBodyOverTheCapIs413() throws Exception {
    String big = "{\"x\":\"" + "a".repeat(McpServer.MAX_BODY_BYTES) + "\"}";
    var r = send(post(big));
    assertThat(r.statusCode()).isEqualTo(413);
  }

  @Test
  void aBackedUpFlowOrASwitchedOffToolIsAToolErrorInWords() throws Exception {
    var weather = endpoint.deploy(tool("weather", null), a -> message("\"ok\""));
    weather.overloaded = true;
    var busy = json(send(modernPost("tools/call", "\"name\":\"weather\"").header("Mcp-Name", "weather")));
    assertThat(busy.at("/result/isError").asBoolean()).isTrue();
    assertThat(busy.at("/result/content/0/text").asString()).contains("busy", "Try again");
  }
}

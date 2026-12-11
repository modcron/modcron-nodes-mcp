// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;

/**
 * Whatever a stranger sends, the endpoint answers in words: a JSON-RPC error (or a tool error) with
 * a 4xx status, never a 500, never a crash, and the flow never sees it.
 */
class InputRobustnessTest {
  static final HttpClient HTTP = HttpClient.newHttpClient();
  static final String META =
      "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
          + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

  TestEndpoint endpoint;
  HttpFront front;
  TestEndpoint.Member weather;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    front = new HttpFront(new McpServer(endpoint));
    weather =
        endpoint.deploy(
            tool("weather", null, TestEndpoint.input("city", "string", true)), a -> message("\"ok\""));
  }

  @AfterEach
  void stop() {
    front.close();
  }

  HttpResponse<String> post(String body, String method, String name) throws Exception {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(front.url()))
            .header("Authorization", "Bearer " + TestEndpoint.KEY)
            .header("Content-Type", "application/json")
            .header("MCP-Protocol-Version", "2026-07-28")
            .POST(HttpRequest.BodyPublishers.ofString(body));
    if (method != null) b.header("Mcp-Method", method);
    if (name != null) b.header("Mcp-Name", name);
    return HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
  }

  static Stream<Arguments> unusualRequests() {
    String deep = "[".repeat(5000) + "]".repeat(5000);
    return Stream.of(
        Arguments.of("empty body", "", null, null),
        Arguments.of("not JSON", "hello", null, null),
        Arguments.of("cut short", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/l", null, null),
        Arguments.of("a JSON string", "\"tools/list\"", null, null),
        Arguments.of("a number", "42", null, null),
        Arguments.of("null", "null", null, null),
        Arguments.of("an empty batch", "[]", null, null),
        Arguments.of("nested 5000 deep", deep, null, null),
        Arguments.of("nested 5000 deep in params",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":" + deep + "}", "tools/list", null),
        Arguments.of("extra text after the JSON", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"} xyz", null, null),
        Arguments.of("method a number", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":7}", null, null),
        Arguments.of("jsonrpc 1.0", "{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"tools/list\"}", null, null),
        Arguments.of("id an object", "{\"jsonrpc\":\"2.0\",\"id\":{},\"method\":\"tools/list\"}", null, null),
        Arguments.of("id a fraction", "{\"jsonrpc\":\"2.0\",\"id\":1.5,\"method\":\"tools/list\"}", null, null),
        Arguments.of("params a string", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":\"x\"}", "tools/list", null),
        Arguments.of("_meta a string", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":\"x\"}}", "tools/list", null),
        Arguments.of("version a number",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":20260728,\"io.modelcontextprotocol/clientCapabilities\":{}}}}",
            "tools/list", null),
        Arguments.of("capabilities a list",
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":[]}}}",
            "tools/list", null),
        Arguments.of("name a number", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":5," + META + "}}", "tools/call", "5"),
        Arguments.of("Mcp-Name bad base64", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"weather\"," + META + "}}", "tools/call", "=?base64?!!!?="),
        Arguments.of("Mcp-Name empty base64", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"weather\"," + META + "}}", "tools/call", "=?base64??="),
        Arguments.of("huge number", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"x\":1e999999999," + META + "}}", "tools/list", null),
        Arguments.of("a lone surrogate", "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"\\ud800\"," + META + "}}", "tools/call", "x"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("unusualRequests")
  void isAnsweredInWordsAndNeverRunsTheFlow(String what, String body, String method, String name) throws Exception {
    HttpResponse<String> r = post(body, method, name);
    assertThat(r.statusCode()).as(what + ": " + r.body()).isBetween(200, 499);
    if (r.statusCode() != 202) {
      JsonNode answer = Protocol.JSON.readTree(r.body());
      boolean words =
          answer.at("/error/message").isString() && !answer.at("/error/message").asString().isBlank()
              || answer.at("/result/tools").isArray();
      assertThat(words).as(what + ": " + r.body()).isTrue();
    }
    assertThat(weather.calls.get()).as(what).isZero();
    assertThat(endpoint.log).as(what).noneMatch(l -> l.contains("could not answer"));
    assertThat(post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{" + META + "}}", "tools/list", null).body())
        .as(what + ": the endpoint still answers afterwards")
        .contains("\"weather\"");
  }

  static Stream<Arguments> wrongArguments() {
    return Stream.of(
        Arguments.of("arguments a list", "[\"Leeds\"]", "must be a JSON object"),
        Arguments.of("arguments a string", "\"Leeds\"", "must be a JSON object"),
        Arguments.of("city a number", "{\"city\":7}", "'city' must be a string, not an integer"),
        Arguments.of("city an object", "{\"city\":{\"name\":\"Leeds\"}}", "'city' must be a string, not an object"),
        Arguments.of("city null", "{\"city\":null}", "'city' is required"),
        Arguments.of("an extra input", "{\"city\":\"Leeds\",\"country\":\"UK\"}", "'country' is not an input"),
        Arguments.of("empty object", "{}", "'city' is required"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("wrongArguments")
  void wrongArgumentsAreAToolErrorTheModelCanActOn(String what, String arguments, String words) throws Exception {
    HttpResponse<String> r =
        post(
            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"weather\",\"arguments\":"
                + arguments + "," + META + "}}",
            "tools/call",
            "weather");
    JsonNode answer = Protocol.JSON.readTree(r.body());
    assertThat(r.statusCode()).isEqualTo(200);
    assertThat(answer.at("/result/isError").asBoolean()).as(r.body()).isTrue();
    assertThat(answer.at("/result/content/0/text").asString()).contains(words);
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void typesTheSchemaAllowsAreTaken() throws Exception {
    endpoint.deploy(
        new McpTool.Config("home", "count", "d",
            List.of(TestEndpoint.input("n", "integer", true), TestEndpoint.input("x", "number", false)), null, null),
        a -> message("\"ok\""));
    String call = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"count\",\"arguments\":%s," + META + "}}";
    assertThat(post(call.formatted("{\"n\":3.0,\"x\":2}"), "tools/call", "count").body()).contains("\"text\":\"ok\"");
    assertThat(post(call.formatted("{\"n\":3.5}"), "tools/call", "count").body()).contains("'n' must be an integer, not a number");
    assertThat(post(call.formatted("{\"n\":\"3\"}"), "tools/call", "count").body()).contains("'n' must be an integer, not a string");
  }

  @Test
  void hugeBodiesAreRefusedBeforeTheyAreParsed() throws Exception {
    String huge = "{\"x\":\"" + "a".repeat(McpServer.MAX_BODY_BYTES) + "\"}";
    assertThat(post(huge, "tools/list", null).statusCode()).isEqualTo(413);
    // no Content-Length (sent in chunks): counted once read
    HttpRequest chunked =
        HttpRequest.newBuilder(URI.create(front.url()))
            .header("Authorization", "Bearer " + TestEndpoint.KEY)
            .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(huge.getBytes())))
            .build();
    HttpResponse<String> r = HTTP.send(chunked, HttpResponse.BodyHandlers.ofString());
    assertThat(r.statusCode()).isEqualTo(413);
    assertThat(r.body()).contains("KiB");
    // multi-byte text under the cap in characters, over it in bytes
    String wide = "{\"x\":\"" + "é".repeat(McpServer.MAX_BODY_BYTES / 2 + 10) + "\"}";
    assertThat(post(wide, "tools/list", null).statusCode()).isEqualTo(413);
  }

  @Test
  void aBodyShorterThanItsContentLengthIsAnsweredInWords() throws Exception {
    int port = front.server.getAddress().getPort();
    String part = "{\"jsonrpc\":\"2.0\",\"id\":1,";
    try (java.net.Socket s = new java.net.Socket("127.0.0.1", port)) {
      s.setSoTimeout(5000); // a bounded wait
      var out = s.getOutputStream();
      out.write(("POST /mcp/home HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\nAuthorization: Bearer " + TestEndpoint.KEY
              + "\r\nConnection: close\r\nContent-Type: application/json\r\nMCP-Protocol-Version: 2026-07-28\r\nContent-Length: 200\r\n\r\n"
              + part)
          .getBytes(java.nio.charset.StandardCharsets.UTF_8));
      out.flush();
      s.shutdownOutput(); // the agent stops sending, 170-odd bytes short
      String answer = new String(s.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
      // the listener either refuses the short body in words or closes the connection; never a 500
      if (!answer.isEmpty()) {
        assertThat(answer).startsWith("HTTP/1.1 4").contains("\"message\"");
      }
    }
    assertThat(weather.calls.get()).isZero();
    assertThat(post("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{" + META + "}}", "tools/list", null).body())
        .as("the endpoint still answers afterwards")
        .contains("\"weather\"");
    assertThat(McpServer.decodeHeader("=?base64?!!!?=")).isNull();
  }
}

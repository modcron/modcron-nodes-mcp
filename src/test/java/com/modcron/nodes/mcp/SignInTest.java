// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.kit.KitHttp;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.testing.NodeHarness;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * An MCP server service that signs in: the client sends the access token the server keeps for the
 * service, as Bearer, never the key; a refused token is renewed without a tool being called twice.
 * The stand-in is this plugin's own endpoint, whose key plays the token the remote server accepts.
 */
class SignInTest {
  static final String TOKEN = "token-the-server-accepts";
  static final String OLD_TOKEN = "token-the-server-no-longer-accepts";

  TestEndpoint endpoint;
  TestEndpoint.Member weather;
  HttpFront front;

  @BeforeEach
  void start() throws Exception {
    endpoint = new TestEndpoint();
    endpoint.settings = new McpEndpoint("/mcp/home", null, "Home", "Tools for the house.", TOKEN, List.of(), 60);
    weather =
        endpoint.deploy(
            tool("weather", null, input("city", "string", true)),
            a -> message("{\"forecast\":\"rain in " + a.get("city").stringValue() + "\"}"));
    front = new HttpFront(new McpServer(endpoint));
  }

  @AfterEach
  void stop() {
    front.close();
  }

  /** The server's side of a sign-in: the tokens it gives, and how often it was asked to renew. */
  static final class Server implements ServiceSignIn.Source {
    final List<String> tokens = new ArrayList<>();
    final AtomicInteger renewals = new AtomicInteger();
    NodeError fails;
    NodeError renewalFails;
    boolean renews = true;

    Server(String current, String... renewed) {
      tokens.add(current);
      tokens.addAll(List.of(renewed));
    }

    @Override
    public String current() throws NodeError {
      if (fails != null) throw fails;
      return tokens.getFirst();
    }

    @Override
    public String renewed() throws NodeError {
      if (!renews) return current(); // as a form: no renewal, the current token again
      renewals.incrementAndGet();
      if (fails != null) throw fails;
      if (renewalFails != null) throw renewalFails;
      if (tokens.size() > 1) tokens.removeFirst();
      return tokens.getFirst();
    }

    @Override
    public boolean renews() {
      return renews;
    }
  }

  /** A service that signs in, with a key and a key header set as well, which must never be sent. */
  RemoteServer signedIn(String protocol) {
    return new RemoteServer(
        front.url(), "sign-in", TestEndpoint.KEY, "X-API-Key", null, null, List.of("weather.read"), protocol);
  }

  McpClient client(RemoteServer server, Server signIn) throws NodeError {
    KitHttp.Builder b =
        KitHttp.builder(HttpClient.newBuilder(), McpClient.origin(server))
            .service("the MCP server 'remote'")
            .timeout(McpClient.SHORT_WAIT)
            .waits(d -> {});
    return McpClient.of(
        b, server, NodeMemory.UNCOUNTED, signIn == null ? null : new ServiceSignIn("remote", server.url(), signIn));
  }

  JsonNode callWeather(McpClient c, String city) throws NodeError {
    McpClient.Era era = c.era();
    McpClient.Tool t = c.tools(era).find("weather");
    return c.call(era, t, arguments(city), Duration.ofSeconds(5));
  }

  static JsonNode arguments(String city) {
    return Protocol.NODES.objectNode().put("city", city);
  }

  static String forecast(JsonNode result) {
    return result.at("/structuredContent/forecast").asString();
  }

  @Test
  void aSignedInServiceSendsTheAccessTokenAsBearerAndNeverTheKey() throws Exception {
    for (String protocol : List.of("auto", "2026-07-28", "initialize")) {
      try (McpClient c = client(signedIn(protocol), new Server(TOKEN))) {
        assertThat(forecast(callWeather(c, "Hull"))).as(protocol).isEqualTo("rain in Hull");
      }
    }
    assertThat(weather.calls.get()).isEqualTo(3);
    // MCP: the token in the Authorization header of every request, never in the query
    assertThat(front.requestHeaders).isNotEmpty();
    for (Map<String, List<String>> h : front.requestHeaders) {
      assertThat(h.get("authorization")).containsExactly("Bearer " + TOKEN);
      assertThat(h).doesNotContainKey("x-api-key");
      assertThat(h.toString()).doesNotContain(TestEndpoint.KEY);
    }
    assertThat(front.requestQueries).allSatisfy(q -> assertThat(q).doesNotContain(TOKEN));
  }

  @Test
  void aServiceSavedWithoutAuthenticationSendsItsKeyAsBefore() throws Exception {
    endpoint.settings = TestEndpoint.settings(60, List.of());
    for (RemoteServer s :
        List.of(
            new RemoteServer(front.url(), TestEndpoint.KEY, null, "auto"),
            new RemoteServer(front.url(), "key", TestEndpoint.KEY, null, null, null, null, "auto"))) {
      try (McpClient c = client(s, null)) {
        assertThat(forecast(callWeather(c, "Leeds"))).isEqualTo("rain in Leeds");
      }
    }
    assertThat(new RemoteServer(front.url(), TestEndpoint.KEY, null, "auto").signsIn()).isFalse();
  }

  @Test
  void aTokenRefusedOnARequestThatChangesNothingIsRenewedOnceAndTheToolRunsOnce() throws Exception {
    Server server = new Server(OLD_TOKEN, TOKEN);
    try (McpClient c = client(signedIn("auto"), server)) {
      assertThat(forecast(callWeather(c, "York"))).isEqualTo("rain in York");
    }
    assertThat(server.renewals.get()).isEqualTo(1);
    assertThat(weather.calls.get()).isEqualTo(1);
  }

  @Test
  void aToolCallRefusedForItsTokenIsNotSentAgainButTheNextOneHasARenewedToken() throws Exception {
    Server server = new Server(OLD_TOKEN, TOKEN);
    // the stateless revision fixed and the list read with the good token: the call meets the old one
    McpClient.Tool t;
    try (McpClient c = client(signedIn("2026-07-28"), new Server(TOKEN))) {
      t = c.tools(McpClient.Era.MODERN).find("weather");
    }
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      assertThatThrownBy(() -> c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5)))
          .isInstanceOf(McpClient.KeyRefused.class)
          .hasMessageContaining("refused the sign-in (401)")
          .hasMessageContaining("not run")
          .hasMessageContaining("Send the message again")
          .message()
          .doesNotContain(OLD_TOKEN)
          .doesNotContain(TOKEN);
    }
    assertThat(weather.calls.get()).isZero();
    assertThat(server.renewals.get()).isEqualTo(1);
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      assertThat(forecast(c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5))))
          .isEqualTo("rain in Hull");
    }
    assertThat(weather.calls.get()).isEqualTo(1);
  }

  @Test
  void aTokenRefusedEvenWhenRenewedSaysToSignInAgain() throws Exception {
    Server server = new Server(OLD_TOKEN, "also-refused");
    try (McpClient c = client(signedIn("auto"), server)) {
      assertThatThrownBy(() -> callWeather(c, "Hull"))
          .isInstanceOf(McpClient.KeyRefused.class)
          .hasMessageContaining("refused the sign-in (401)")
          .hasMessageContaining("Sign the service in again");
    }
    assertThat(server.renewals.get()).isEqualTo(1);
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aServiceThatNeedsSigningInSendsNothingAndSaysSoAsItIs() throws Exception {
    Server server = new Server(TOKEN);
    server.fails = new NeedsSigningIn("remote", "Service 'remote' needs signing in.");
    McpClient.Tool t = new McpClient.Tool("weather", "", Protocol.NODES.objectNode());
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      // as the server said it: the client's callers (MCP Call, the Bridge) each put their own way out first
      assertThatThrownBy(() -> c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5)))
          .isInstanceOf(NeedsSigningIn.class)
          .hasMessage("Service 'remote' needs signing in.");
    }
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void noTokenNowSaysNothingWasDoneNeverThatTheToolMayHaveRun() throws Exception {
    Server server = new Server(TOKEN);
    server.fails = new NodeError("the provider could not be reached");
    McpClient.Tool t = new McpClient.Tool("weather", "", Protocol.NODES.objectNode());
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      assertThatThrownBy(() -> c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5)))
          .isInstanceOf(ServiceSignIn.TokenUnavailable.class)
          .hasMessageContaining("nothing was done")
          .message()
          .doesNotContain("may have been carried out");
    }
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aCallRefusedForAScopeAsksForItAndRenewsNothing() throws Exception {
    // MCP: 403 with error="insufficient_scope" is about what the sign-in allows, not the token
    com.sun.net.httpserver.HttpServer refusing =
        com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    refusing.createContext(
        "/mcp",
        ex -> {
          try (ex) {
            ex.getRequestBody().readAllBytes();
            ex.getResponseHeaders()
                .add("WWW-Authenticate", "Bearer error=\"insufficient_scope\", scope=\"weather.write\"");
            ex.sendResponseHeaders(403, -1);
          }
        });
    refusing.start();
    try {
      String url = "http://127.0.0.1:" + refusing.getAddress().getPort() + "/mcp";
      Server server = new Server(TOKEN, "renewed");
      McpClient.Tool t = new McpClient.Tool("weather", "", Protocol.NODES.objectNode());
      try (McpClient c =
          client(new RemoteServer(url, "sign-in", null, null, null, null, null, "2026-07-28"), server)) {
        assertThatThrownBy(() -> c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5)))
            .isInstanceOf(McpClient.KeyRefused.class)
            .hasMessageContaining("(403)")
            .hasMessageContaining("may lack a scope");
      }
      assertThat(server.renewals.get()).isZero();
    } finally {
      refusing.stop(0);
    }
  }

  @Test
  void aKeyServiceThroughMcpCallIsUnchanged() {
    endpoint.settings = TestEndpoint.settings(60, List.of());
    try (NodeHarness h =
        NodeHarness.of(McpCall.class)
            .service("remote", new RemoteServer(front.url(), TestEndpoint.KEY, null, "auto"))
            .config(Map.of("server", "remote", "tool", "weather"))
            .start()) {
      h.send("{\"city\":\"Leeds\"}");
      assertThat(h.next("out").payload().at("/structuredContent/forecast").asString()).isEqualTo("rain in Leeds");
    }
  }

  /** The stateless revision fixed, and the tool known, so the tool call is the only request. */
  McpClient.Tool knownTool() throws NodeError {
    try (McpClient c = client(signedIn("2026-07-28"), new Server(TOKEN))) {
      return c.tools(McpClient.Era.MODERN).find("weather");
    }
  }

  String toolCallWords(Server server, McpClient.Tool t) {
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5));
      return null;
    } catch (NodeError e) {
      return e.getMessage();
    }
  }

  @Test
  void aRenewalThatGivesTheSameTokenBackIsNotCalledARenewal() throws Exception {
    McpClient.Tool t = knownTool();
    Server server = new Server(OLD_TOKEN); // the server renewed a moment ago: the same token again
    String words = toolCallWords(server, t);
    assertThat(words)
        .contains("refused the sign-in (401)", "not run", "renewed a moment ago", "sign the service in again")
        .doesNotContain("Modcron has renewed");
    assertThat(server.renewals.get()).isEqualTo(1);
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aRenewedTokenRefusedAtTheNextMessageSaysToSignInAgainAndRenewsNoMore() throws Exception {
    McpClient.Tool t = knownTool();
    // the server accepts neither: the sign-in itself is no longer good
    Server server = new Server(OLD_TOKEN, "renewed-but-refused-too");
    assertThat(toolCallWords(server, t)).contains("Modcron has renewed the sign-in");
    for (int message = 2; message <= 4; message++) {
      assertThat(toolCallWords(server, t)).as("message " + message).startsWith("Sign the service in again");
    }
    assertThat(server.renewals.get()).isEqualTo(1);
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aRenewedTokenThatWorkedIsRenewedAgainWhenRefusedLater() throws Exception {
    McpClient.Tool t = knownTool();
    Server server = new Server(OLD_TOKEN, TOKEN, "renewed-later");
    assertThat(toolCallWords(server, t)).contains("Modcron has renewed the sign-in");
    assertThat(toolCallWords(server, t)).isNull(); // TOKEN works: no longer suspect
    endpoint.settings = new McpEndpoint("/mcp/home", null, "Home", "Tools for the house.", "renewed-later", List.of(), 60);
    assertThat(toolCallWords(server, t)).contains("Modcron has renewed the sign-in");
    assertThat(toolCallWords(server, t)).isNull();
    assertThat(server.renewals.get()).isEqualTo(2);
  }

  @Test
  void theFormCannotRenewAndSaysToSignInAgainNotToSendAMessage() throws Exception {
    Server server = new Server(OLD_TOKEN, TOKEN);
    server.renews = false;
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      assertThatThrownBy(() -> c.tools(McpClient.Era.MODERN))
          .hasMessageStartingWith("Sign the service in again")
          .hasMessageContaining("tools could not be listed")
          .message()
          .doesNotContain("message");
    }
    assertThat(server.renewals.get()).isZero();
  }

  @Test
  void aRenewalThatCannotReachTheProviderAfterARefusedCallSaysTheToolWasNotRun() throws Exception {
    McpClient.Tool t = knownTool();
    Server server = new Server(OLD_TOKEN, TOKEN);
    server.renewalFails = new NodeError("the provider could not be reached");
    String words = toolCallWords(server, t);
    assertThat(words)
        .contains("refused the sign-in (401)", "not run", "could not be renewed now", "the provider could not be reached")
        .doesNotContain("nothing was sent");
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aServerThatListsToAnyoneButRefusesEveryCallSaysToSignInAgainAtTheSecondMessage() throws Exception {
    // the list is answered without a look at the token; only tools/call is refused
    com.sun.net.httpserver.HttpServer open = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
    open.createContext(
        "/mcp",
        ex -> {
          try (ex) {
            tools.jackson.databind.JsonNode asked = Protocol.JSON.readTree(ex.getRequestBody().readAllBytes());
            if (!asked.path("method").asString("").equals("tools/list")) {
              ex.sendResponseHeaders(401, -1);
              return;
            }
            byte[] body =
                ("{\"jsonrpc\":\"2.0\",\"id\":" + asked.get("id")
                        + ",\"result\":{\"tools\":[{\"name\":\"weather\",\"inputSchema\":{\"type\":\"object\"}}]}}")
                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
          }
        });
    open.start();
    try {
      RemoteServer s =
          new RemoteServer(
              "http://127.0.0.1:" + open.getAddress().getPort() + "/mcp", "sign-in", null, null, null, null, null, "2026-07-28");
      Server server = new Server(OLD_TOKEN, "renewed-but-refused-too");
      List<String> words = new ArrayList<>();
      for (int message = 1; message <= 3; message++) {
        try (McpClient c = client(s, server)) {
          McpClient.Tool t = c.tools(McpClient.Era.MODERN).find("weather");
          c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5));
          words.add(null);
        } catch (NodeError e) {
          words.add(e.getMessage());
        }
      }
      assertThat(words.get(0)).contains("Modcron has renewed the sign-in");
      assertThat(words.get(1)).startsWith("Sign the service in again");
      assertThat(words.get(2)).startsWith("Sign the service in again");
      assertThat(server.renewals.get()).isEqualTo(1);
    } finally {
      open.stop(0);
    }
  }

  @Test
  void theSameTokenBackIsNotRememberedAsRenewedSoALaterRenewalIsAskedFor() throws Exception {
    McpClient.Tool t = knownTool();
    // first renewal: the same token (renewed a moment ago); a minute later: one that works
    Server server = new Server(OLD_TOKEN, OLD_TOKEN, TOKEN);
    assertThat(toolCallWords(server, t)).contains("renewed a moment ago");
    assertThat(toolCallWords(server, t)).contains("Modcron has renewed the sign-in");
    assertThat(toolCallWords(server, t)).isNull();
    assertThat(server.renewals.get()).isEqualTo(2);
    assertThat(weather.calls.get()).isEqualTo(1);
  }

  @Test
  void aSignInThatEndsAtTheRenewalAfterARefusedToolCallSaysTheToolWasNotRun() throws Exception {
    McpClient.Tool t = knownTool();
    Server server = new Server(OLD_TOKEN, TOKEN);
    server.renewalFails = new NeedsSigningIn("remote", "Service 'remote' is not signed in");
    NeedsSigningIn ended;
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      ended =
          org.junit.jupiter.api.Assertions.assertThrows(
              NeedsSigningIn.class, () -> c.call(McpClient.Era.MODERN, t, arguments("Hull"), Duration.ofSeconds(5)));
    }
    // the call was sent and refused before the renewal ended the sign-in: never "nothing was sent"
    assertThat(front.requestHeaders).isNotEmpty();
    assertThat(weather.calls.get()).isZero();
    assertThat(ServiceSignIn.wayOut(ended).getMessage())
        .startsWith("Sign in to the MCP server service 'remote' in Settings › Services.")
        .contains("The tool was not run: ")
        .doesNotContainIgnoringCase("nothing was sent");
  }

  @Test
  void aRefusedReadWhoseRenewalCannotReachTheProviderSaysNothingWasDone() throws Exception {
    // the list is a read: refused, the kit asks for a renewed token, and the provider is not reached
    Server server = new Server(OLD_TOKEN, TOKEN);
    server.renewalFails = new NodeError("the provider could not be reached");
    try (McpClient c = client(signedIn("2026-07-28"), server)) {
      assertThatThrownBy(() -> c.tools(McpClient.Era.MODERN))
          .isInstanceOf(ServiceSignIn.TokenUnavailable.class)
          .hasMessageContaining("so nothing was done: ")
          .hasMessageContaining("the provider could not be reached")
          .message()
          .doesNotContain("nothing was sent");
    }
    assertThat(front.requestHeaders).as("the read was sent and refused").isNotEmpty();
    assertThat(server.renewals.get()).isEqualTo(1);
  }
}

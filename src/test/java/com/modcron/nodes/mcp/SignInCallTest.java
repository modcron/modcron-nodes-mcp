// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static com.modcron.nodes.mcp.TestEndpoint.message;
import static com.modcron.nodes.mcp.TestEndpoint.tool;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Message;
import com.modcron.node.NeedsSigningIn;
import com.modcron.testing.NodeHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * MCP Call with a service that signs in, through the engine as a server runs it: the token the
 * server keeps for the service reaches the remote server, a service set to a fixed key is not one
 * that signs in, and one that needs signing in sends nothing.
 */
class SignInCallTest {
  static final String TOKEN = "token-the-server-accepts";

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

  RemoteServer signsIn() {
    return new RemoteServer(front.url(), "sign-in", null, null, null, null, null, "auto");
  }

  NodeHarness.Builder call(RemoteServer server) {
    return NodeHarness.of(McpCall.class).service("remote", server).config(Map.of("server", "remote", "tool", "weather"));
  }

  @Test
  void aServiceThatSignsInCallsWithTheTokenTheServerKeeps() {
    try (NodeHarness h = call(signsIn()).accessToken("remote", TOKEN).start()) {
      h.send("{\"city\":\"Hull\"}");
      Message out = h.next("out");
      assertThat(out.payload().at("/structuredContent/forecast").asString()).isEqualTo("rain in Hull");
      assertThat(String.join("\n", h.log())).doesNotContain(TOKEN);
    }
    assertThat(weather.calls.get()).isEqualTo(1);
    assertThat(front.requestHeaders).allSatisfy(hd -> assertThat(hd.get("authorization")).containsExactly("Bearer " + TOKEN));
  }

  @Test
  void aRefusedTokenIsRenewedOnceThroughTheServer() {
    try (NodeHarness h =
        call(signsIn()).accessToken("remote", "old-token").renewedAccessToken("remote", TOKEN).start()) {
      h.send("{\"city\":\"York\"}");
      assertThat(h.next("out").payload().at("/structuredContent/forecast").asString()).isEqualTo("rain in York");
      assertThat(h.renewals("remote")).isEqualTo(1);
    }
    assertThat(weather.calls.get()).isEqualTo(1);
  }

  @Test
  void aServiceThatNeedsSigningInSendsNothingAndSaysToSignInFirst() {
    try (NodeHarness h = call(signsIn()).accessTokenNeedsSigningIn("remote").start()) {
      h.send("{\"city\":\"Hull\"}");
      Message error = h.nextError();
      assertThat(error.error().what())
          .startsWith("Sign in to the MCP server service 'remote' in Settings › Services. The tool was not run: ")
          .contains("The tool was not run: ")
          .doesNotContain("may have been carried out");
      // a form is given no service that needs signing in (ServiceView's contract)
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.options("tool"))
          .hasMessageStartingWith("Check the MCP server service 'remote' in Settings › Services")
          .hasMessageContaining("signed in");
    }
    assertThat(front.requestHeaders).isEmpty();
    assertThat(weather.calls.get()).isZero();
  }

  @Test
  void aServiceSetToAFixedKeyIsNotOneThatSignsIn() {
    endpoint.settings = TestEndpoint.settings(60, List.of());
    // a token given to it is never asked for: the key goes, as before
    for (RemoteServer s :
        List.of(
            new RemoteServer(front.url(), TestEndpoint.KEY, null, "auto"),
            new RemoteServer(front.url(), "key", TestEndpoint.KEY, null, null, null, null, "auto"))) {
      try (NodeHarness h = call(s).accessTokenNeedsSigningIn("remote").start()) {
        h.send("{\"city\":\"Leeds\"}");
        assertThat(h.next("out").payload().at("/structuredContent/forecast").asString()).isEqualTo("rain in Leeds");
      }
    }
    assertThat(weather.calls.get()).isEqualTo(2);
  }

  @Test
  void theFormListsTheToolsWithTheToken() {
    try (NodeHarness h = call(signsIn()).accessToken("remote", TOKEN).start()) {
      assertThat(h.options("tool")).extracting(com.modcron.node.Choice::value).containsExactly("weather");
    }
  }

  @Test
  void theTypeDeclaresSignInPerServiceFoundFromItsAddress() {
    com.modcron.node.OAuth o = RemoteServer.class.getAnnotation(com.modcron.node.OAuth.class);
    assertThat(o.discoverFromField()).isEqualTo("url");
    assertThat(o.signInField()).isEqualTo("authentication");
    assertThat(o.signInValue()).isEqualTo(RemoteServer.AUTHENTICATION_SIGN_IN);
    assertThat(o.scopes()).isEmpty();
    assertThat(o.authorizationUrl()).isEmpty();
    assertThat(o.tokenUrl()).isEmpty();
    assertThat(o.scopesField()).isEqualTo("scopes");
    assertThat(o.clientIdField()).isEqualTo("clientId");
    assertThat(o.clientSecretField()).isEqualTo("clientSecret");
    assertThat(NeedsSigningIn.class).isNotNull();
  }

  static com.modcron.node.Field field(String name) throws Exception {
    for (var c : RemoteServer.class.getRecordComponents()) {
      if (c.getName().equals(name)) return c.getAnnotation(com.modcron.node.Field.class);
    }
    throw new AssertionError("no field " + name);
  }

  @Test
  void theClientSecretAndTheKeyAreSecretFieldsShownOnlyForTheirWay() throws Exception {
    assertThat(field("clientSecret").kind()).isEqualTo(com.modcron.node.FieldKind.SECRET);
    assertThat(field("key").kind()).isEqualTo(com.modcron.node.FieldKind.SECRET);
    for (String keyField : List.of("key", "keyHeader")) {
      assertThat(field(keyField).showWhen()).as(keyField).isEqualTo("authentication!=" + RemoteServer.AUTHENTICATION_SIGN_IN);
    }
    for (String signInField : List.of("clientId", "clientSecret", "scopes")) {
      assertThat(field(signInField).showWhen()).as(signInField).isEqualTo("authentication=" + RemoteServer.AUTHENTICATION_SIGN_IN);
    }
  }

  @Test
  void whatIsPrintedHoldsNeitherTheKeyNorTheClientSecret() {
    RemoteServer s =
        new RemoteServer("https://tools.example.com/mcp", "sign-in", "the-key", null, "the-client", "the-client-secret", List.of("a"), "auto");
    assertThat(s.toString()).contains("sign-in").doesNotContain("the-key").doesNotContain("the-client-secret");
  }

  @org.junit.jupiter.params.ParameterizedTest(name = "{0} answer")
  @org.junit.jupiter.params.provider.CsvSource({"json-rpc", "text"})
  void aTokenQuotedBackBareIsNotInTheWords(String shape) throws Exception {
    com.sun.net.httpserver.HttpServer quoting = ClientWordsTest.quoting(shape);
    try (NodeHarness h =
        NodeHarness.of(McpCall.class)
            .service(
                "remote",
                new RemoteServer(ClientWordsTest.url(quoting), "sign-in", null, null, null, null, null, "2026-07-28"))
            .config(Map.of("server", "remote", "tool", "weather"))
            .accessToken("remote", TOKEN)
            .start()) {
      h.send("{}");
      // blanked below the plugin: the kit for its own words, the server for the tokens it gives out
      assertThat(h.nextError().error().what()).contains("MCP server", "*****").doesNotContain(TOKEN);
      assertThat(String.join("\n", h.log())).doesNotContain(TOKEN);
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.options("tool"))
          .message()
          .doesNotContain(TOKEN);
    } finally {
      quoting.stop(0);
    }
  }

  @Test
  void theFormsListWithARefusedTokenSaysToSignInAgainAndAsksForNoRenewal() {
    // the form cannot renew: the configuration form's own source says so
    try (NodeHarness h = call(signsIn()).accessToken("remote", "refused-token").renewedAccessToken("remote", TOKEN).start()) {
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.options("tool"))
          .hasMessageContaining("Sign the service in again")
          .hasMessageContaining("tools could not be listed");
      assertThat(h.renewals("remote")).isZero();
    }
  }
}

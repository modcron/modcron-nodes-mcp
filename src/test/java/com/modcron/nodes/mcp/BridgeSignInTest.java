// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.McpBridgeTest.awaitRead;
import static com.modcron.nodes.mcp.McpBridgeTest.config;
import static com.modcron.nodes.mcp.McpBridgeTest.names;
import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * An MCP Bridge reading from a server that signs in: the token the server keeps for the service goes
 * with each read, a token refused between reads is renewed once and the list read, and a sign-in
 * that cannot be renewed sends nothing, says so in the alarm and keeps the last list offered. The
 * stand-in takes the token as its bearer key and refuses others in the shapes real servers use.
 * Finding where to sign in is the server's part, tested with the service's sign-in.
 */
class BridgeSignInTest {
  /** The token the stand-in takes. */
  static final String TOKEN = StandInRemote.KEY;

  /** The 401 headers of the two servers read without an account: the metadata address appended, and after the path. */
  static final String APPENDED = "Bearer resource_metadata=\"http://127.0.0.1/mcp/.well-known/oauth-protected-resource\"";
  static final String AFTER_PATH =
      "Bearer resource_metadata=\"http://127.0.0.1/.well-known/oauth-protected-resource/mcp\", error=\"invalid_token\","
          + " error_description=\"Missing bearer token\"";

  static RemoteServer signsIn(StandInRemote remote) {
    return new RemoteServer(remote.modernUrl(), RemoteServer.AUTHENTICATION_SIGN_IN, null, null, null, null, null, "auto");
  }

  static NodeHarness.Builder bridge(StandInRemote remote) {
    return NodeHarness.of(McpBridge.class)
        .service("home", TestEndpoint.settings(60, List.of()))
        .service("broker", signsIn(remote))
        .config(config("broker_", "get_quote", "place_order"));
  }

  static NodeHarness started(NodeHarness.Builder b) {
    NodeHarness h = b.start();
    h.advance(Duration.ofSeconds(1));
    awaitRead(h, 1);
    return h;
  }

  @Test
  void aSignedInBridgeReadsWithTheTokenAndNeverSaysIt() throws Exception {
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN))) {
      assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      assertThat(String.join("\n", h.log())).doesNotContain(TOKEN);
      assertThat(remote.refused.get()).isZero();
    }
  }

  @ParameterizedTest(name = "401 {0}")
  @ValueSource(strings = {APPENDED, AFTER_PATH})
  void aTokenRefusedBetweenReadsIsRenewedOnceAndTheListIsRead(String challenge) throws Exception {
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN))) {
      remote.challenge = challenge;
      h.accessToken("broker", "a-token-that-ran-out");
      h.renewedAccessToken("broker", TOKEN);
      remote.remove("place_order"); // so the next read is seen to have worked
      h.advance(Duration.ofMinutes(5));
      awaitRead(h, 2);
      assertThat(names(h)).containsExactly("broker_get_quote");
      assertThat(h.renewals("broker")).isEqualTo(1);
      assertThat(remote.refused.get()).isEqualTo(1); // the refused token, once; the renewed one is taken
      assertThat(String.join("\n", h.log())).doesNotContain(TOKEN).doesNotContain("a-token-that-ran-out");
    }
  }

  @Test
  void startedWhileSignedOutTheBridgeOffersTheListItKeptAndTheAlarmSaysToSignIn(@TempDir Path data) throws Exception {
    try (StandInRemote remote = new StandInRemote()) {
      try (NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN).pluginData(data))) {
        assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      }
      // a restart after the sign-in ended: the service's settings are not handed out
      try (NodeHarness h = bridge(remote).accessTokenNeedsSigningIn("broker").pluginData(data).start()) {
        h.advance(Duration.ofSeconds(1));
        assertThat(h.awaitAlarm().text()).startsWith("Sign in to the MCP server service 'broker' again");
        assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      }
    }
  }

  @Test
  void startedWhileSignedOutTheListKeptForAnotherServiceIsNotOffered(@TempDir Path data) throws Exception {
    try (StandInRemote remote = new StandInRemote()) {
      try (NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN).pluginData(data))) {
        assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      }
      // the node now names another service, signed out: the list kept for 'broker' is not its own
      java.util.Map<String, Object> config = config("broker_", "get_quote", "place_order");
      config.put("server", "files");
      try (NodeHarness h = NodeHarness.of(McpBridge.class)
          .service("home", TestEndpoint.settings(60, List.of()))
          .service("files", signsIn(remote))
          .config(config)
          .accessTokenNeedsSigningIn("files")
          .pluginData(data)
          .start()) {
        h.advance(Duration.ofSeconds(1));
        assertThat(h.awaitAlarm().text()).startsWith("Sign in to the MCP server service 'files' again");
        assertThat(names(h)).isEmpty();
      }
    }
  }

  @Test
  void aRefusalForWantOfARightSaysToCheckTheServiceNotToSignInAgain() throws Exception {
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN))) {
      remote.forbidding = true; // 403: the token is good, the right is missing
      h.advance(Duration.ofMinutes(5));
      assertThat(h.awaitAlarm().text()).startsWith("Check the MCP server service 'broker'").contains("Tick the scope");
    }
  }

  @Test
  void withTheLongestServiceNameTheAlarmStillSaysWhatToDoFirstWithinItsLength() throws Exception {
    String name = "s".repeat(100); // the longest service name a server takes
    java.util.Map<String, Object> config = config("broker_", "get_quote");
    config.put("server", name);
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = NodeHarness.of(McpBridge.class)
            .service("home", TestEndpoint.settings(60, List.of()))
            .service(name, signsIn(remote))
            .config(config)
            .accessTokenNeedsSigningIn(name)
            .start()) {
      h.advance(Duration.ofSeconds(1));
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).startsWith("Sign in to the MCP server service '" + name + "' again (Settings › Services)");
      assertThat(alarm.length()).isLessThanOrEqualTo(200);
    }
  }

  @Test
  void aTokenRefusedEvenAfterItsRenewalAlsoSaysToSignInFirst() throws Exception {
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN))) {
      remote.refusing = true; // every token is refused now, a renewed one too
      h.renewedAccessToken("broker", "another-token-it-refuses");
      h.advance(Duration.ofMinutes(5));
      assertThat(h.awaitAlarm().text()).startsWith("Sign in to the MCP server service 'broker' again");
    }
  }

  @Test
  void aSignInThatCannotBeRenewedSendsNothingTheAlarmSaysToSignInAndTheLastListStays() throws Exception {
    try (StandInRemote remote = new StandInRemote();
        NodeHarness h = started(bridge(remote).accessToken("broker", TOKEN))) {
      int lists = remote.lists.get();
      h.accessTokenNeedsSigningIn("broker");
      h.advance(Duration.ofMinutes(5));
      String alarm = h.awaitAlarm().text();
      assertThat(alarm).startsWith("Sign in to the MCP server service 'broker' again")
          .contains("The list read ").contains("is offered meanwhile");
      // the way out is said once: MCP Call's own words for a needed sign-in are not put in front again
      assertThat(alarm.split("Sign in to", -1)).as(alarm).hasSize(2);
      assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      assertThat(remote.lists.get()).isEqualTo(lists);
      assertThat(remote.refused.get()).isZero();
    }
  }
}

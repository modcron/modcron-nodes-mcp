// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Choice;
import com.modcron.node.HttpReply;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

/**
 * The MCP Bridge run by a real engine with its endpoint (the test harness starts the endpoint
 * service with the node), against a stand-in remote server with a fixed key: what it reads, what the
 * endpoint offers from it, and the message a call becomes. The harness wires no reply connector, so
 * a call that reaches the flow ends with the wait running out.
 */
class McpBridgeTest {
  static StandInRemote remote;

  @BeforeAll
  static void start() throws Exception {
    remote = new StandInRemote();
  }

  @AfterAll
  static void stop() throws Exception {
    remote.close();
  }

  static Map<String, Object> config(String prefix, String... tools) {
    Map<String, Object> c = new HashMap<>(Map.of("endpoint", "home", "server", "broker", "tools", List.of(tools), "waitSeconds", 1));
    if (prefix != null) c.put("prefix", prefix);
    return c;
  }

  static NodeHarness.Builder bridge(RemoteServer server, Map<String, Object> config) {
    return NodeHarness.of(McpBridge.class)
        .service("home", TestEndpoint.settings(60, List.of()))
        .service("broker", server)
        .config(config);
  }

  static NodeHarness started(NodeHarness.Builder b) {
    NodeHarness h = b.start();
    h.advance(Duration.ofSeconds(1)); // the first read is due at once after start, on the engine's clock
    awaitRead(h, 1);
    return h;
  }

  /** Waits until the bridge has tried {@code n} reads in all (each says so in the node log). */
  static void awaitRead(NodeHarness h, int n) {
    long end = System.nanoTime() + Duration.ofSeconds(30).toNanos(); // a hang bound, not a time check
    while (h.log().stream().filter(l -> l.contains("Read the tools of")).count() < n) {
      if (System.nanoTime() > end) throw new AssertionError("No read in 30 s: " + h.log());
      Thread.onSpinWait();
      try {
        Thread.sleep(5);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
    }
  }

  static JsonNode list(NodeHarness h) {
    return EndpointHarnessTest.json(EndpointHarnessTest.post(h, TestEndpoint.KEY, "tools/list", null, ""));
  }

  static List<String> names(NodeHarness h) {
    List<String> names = new ArrayList<>();
    for (JsonNode t : list(h).at("/result/tools")) names.add(t.path("name").asString());
    return names;
  }

  static HttpReply call(NodeHarness h, String name, String argumentsJson) {
    return EndpointHarnessTest.post(h, TestEndpoint.KEY, "tools/call", name,
        "\"name\":\"" + name + "\",\"arguments\":" + argumentsJson);
  }

  static String words(HttpReply r) {
    return EndpointHarnessTest.json(r).at("/result/content/0/text").asString();
  }

  @Test
  void offersOnlyTheTickedToolsUnderThePrefixWithTheRemoteServersOwnDescriptionSchemasAndHints() {
    try (NodeHarness h = started(bridge(remote.modern(), config("broker_", "get_quote", "place_order")))) {
      assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      JsonNode quote = list(h).at("/result/tools/0");
      assertThat(quote.path("description").asString()).isEqualTo("A share's price.");
      assertThat(quote.path("title").asString()).isEqualTo("Quote");
      assertThat(quote.at("/inputSchema/required/0").asString()).isEqualTo("symbol");
      assertThat(quote.at("/outputSchema/properties/price/type").asString()).isEqualTo("number");
      assertThat(quote.at("/annotations/readOnlyHint").asBoolean()).isTrue();
      assertThat(quote.at("/annotations/openWorldHint").asBoolean()).isTrue();
      JsonNode order = list(h).at("/result/tools/1");
      assertThat(order.at("/annotations/destructiveHint").asBoolean()).isTrue();
      assertThat(order.at("/annotations/readOnlyHint").asBoolean()).isFalse();
    }
  }

  @Test
  void aCallIsOneMessageWhosePayloadIsTheArgumentsAndWhoseTagsSayWhichToolWithoutThePrefix() {
    try (NodeHarness h = started(bridge(remote.modern(), config("broker_", "get_quote")))) {
      HttpReply r = call(h, "broker_get_quote", "{\"symbol\":\"AAPL\"}");
      Message m = h.next("out");
      assertThat(m.payload().toString()).isEqualTo("{\"symbol\":\"AAPL\"}");
      assertThat(m.tags()).contains("mcp-tool:get_quote", "mcp-name:broker_get_quote", "mcp-server:broker");
      assertThat(words(r)).contains("'broker_get_quote' did not answer in time");
    }
  }

  @Test
  void argumentsThatDoNotFitTheRemoteSchemaAreRefusedAtTheBridgeAndTheFlowNeverSeesThem() {
    try (NodeHarness h = started(bridge(remote.modern(), config("broker_", "get_quote")))) {
      HttpReply r = call(h, "broker_get_quote", "{\"symbol\":7,\"venue\":\"x\"}");
      assertThat(EndpointHarnessTest.json(r).at("/result/isError").asBoolean()).isTrue();
      assertThat(words(r)).contains("The tool was not run", "arguments.symbol must be a string",
          "arguments.venue is not an input of this tool");
      h.expectNothing(Duration.ofMillis(300));
    }
  }

  @Test
  void nothingTickedOffersNothing() {
    try (NodeHarness h = started(bridge(remote.modern(), config(null)))) {
      assertThat(names(h)).isEmpty();
    }
  }

  @Test
  void theTickListMarksTheToolsThatDoNotSayTheyOnlyRead() {
    try (NodeHarness h = started(bridge(remote.modern(), config(null, "get_quote")))) {
      List<Choice> choices = h.options("tools");
      assertThat(choices).extracting(Choice::value).containsExactly("get_quote", "get_chart", "place_order");
      assertThat(choices).extracting(Choice::label)
          .containsExactly("get_quote", "get_chart · changes things", "place_order · changes things");
    }
  }

  @Test
  void aServerThatCannotBeReachedAtStartOffersNothingAndTheAlarmSaysWhatToCheckFirst() throws Exception {
    String closed = "http://127.0.0.1:" + freePort() + "/mcp";
    try (NodeHarness h = started(bridge(StandInRemote.service(closed, StandInRemote.KEY), config(null, "get_quote")))) {
      assertThat(h.awaitAlarm().text())
          .startsWith("Check the MCP server service 'broker': its tools could not be read; next try by 2026-01-01 00:01 UTC. Nothing is offered");
      assertThat(names(h)).isEmpty();
      HttpReply r = call(h, "get_quote", "{\"symbol\":\"AAPL\"}");
      assertThat(words(r)).contains("have not been read yet");
      h.expectNothing(Duration.ofMillis(300));
    }
  }

  @Test
  void aWrongKeyIsTheAlarmsWordsAndNothingIsOffered() {
    try (NodeHarness h = started(bridge(StandInRemote.service(remote.modernUrl(), "not-the-key"), config(null, "get_quote")))) {
      assertThat(h.awaitAlarm().text()).startsWith("Check the MCP server service 'broker'").contains("401");
      assertThat(names(h)).isEmpty();
    }
  }

  @Test
  void aTickedToolTheServerNoLongerListsLeavesTheListAndACallWithAnOlderListIsToldWhy() throws Exception {
    try (StandInRemote own = new StandInRemote();
        NodeHarness h = started(bridge(own.modern(), config("broker_", "get_quote", "place_order")))) {
      assertThat(names(h)).containsExactly("broker_get_quote", "broker_place_order");
      own.remove("place_order");
      h.advance(Duration.ofMinutes(5)); // the next read
      awaitRead(h, 2);
      assertThat(names(h)).containsExactly("broker_get_quote");
      assertThat(words(call(h, "broker_place_order", "{\"symbol\":\"AAPL\",\"quantity\":1}")))
          .isEqualTo("The MCP server 'broker' no longer offers the tool 'place_order', so 'broker_place_order' did not run."
              + " List the tools again.");
      assertThat(h.awaitAlarm().text()).contains("no longer lists: place_order");
      h.expectNothing(Duration.ofMillis(300));
    }
  }

  @Test
  void aChangedSchemaIsOfferedAtTheNextReadAndCallsAreCheckedAgainstIt() throws Exception {
    try (StandInRemote own = new StandInRemote();
        NodeHarness h = started(bridge(own.modern(), config(null, "get_quote")))) {
      own.quoteNeedsExchange();
      h.advance(Duration.ofMinutes(5));
      awaitRead(h, 2);
      assertThat(words(call(h, "get_quote", "{\"symbol\":\"AAPL\"}"))).contains("arguments.exchange is required");
    }
  }

  @Test
  void theLastListReadIsOfferedAfterARestartWhileTheServerCannotBeReached(@TempDir Path data) throws Exception {
    StandInRemote own = new StandInRemote();
    RemoteServer server = own.modern();
    try (NodeHarness h = started(bridge(server, config(null, "get_quote")).pluginData(data))) {
      assertThat(names(h)).containsExactly("get_quote");
    }
    own.close();
    try (NodeHarness h = started(bridge(server, config(null, "get_quote")).pluginData(data))) {
      assertThat(names(h)).containsExactly("get_quote");
      assertThat(h.awaitAlarm().text()).containsPattern("The list read \\d{4}-\\d\\d-\\d\\d \\d\\d:\\d\\d UTC is offered meanwhile");
    }
  }

  @Test
  void aListKeptForOtherTickedToolsIsNotOfferedAfterARestart(@TempDir Path data) throws Exception {
    StandInRemote own = new StandInRemote();
    RemoteServer server = own.modern();
    try (NodeHarness h = started(bridge(server, config(null, "get_quote")).pluginData(data))) {
      assertThat(names(h)).containsExactly("get_quote");
    }
    own.close();
    try (NodeHarness h = started(bridge(server, config(null, "get_quote", "place_order")).pluginData(data))) {
      assertThat(names(h)).isEmpty();
    }
    try (var files = Files.walk(data)) {
      assertThat(files.filter(f -> f.toString().endsWith(".json")).toList()).hasSize(1);
    }
  }

  @Test
  void aReadThatEndsAfterTheNodeWasReplacedDoesNotPutBackItsOldList(@TempDir Path data) throws Exception {
    try (StandInRemote own = new StandInRemote()) {
      java.util.concurrent.CountDownLatch held = own.holdNextList();
      try (NodeHarness old = bridge(own.modern(), config(null, "get_quote")).pluginData(data).start()) {
        old.advance(Duration.ofSeconds(1)); // its read starts, and waits at the server
        // the node redeployed with one more tool ticked: the new instance starts while the old read is under way
        try (NodeHarness now = started(bridge(own.modern(), config(null, "get_quote", "place_order")).pluginData(data))) {
          assertThat(names(now)).containsExactly("get_quote", "place_order");
          held.countDown(); // the old read ends now
          // the old read has ended once its node says what it did with the list: dropped (or, the fault, put)
          awaitLog(old, "the tools of the MCP server");
          assertThat(names(now)).containsExactly("get_quote", "place_order");
          assertThat(old.log()).anyMatch(l -> l.contains("ended after this node was stopped; its list is dropped"));
          old.close(); // the old instance's stop comes last: it must not remove the new one's list
          assertThat(names(now)).containsExactly("get_quote", "place_order");
        }
      }
      // the kept list is the new instance's, not the one the old read brought
      try (var files = Files.walk(data)) {
        Path kept = files.filter(f -> f.toString().endsWith(".json")).findFirst().orElseThrow();
        assertThat(Protocol.JSON.readTree(Files.readAllBytes(kept)).path("ticked").toString())
            .isEqualTo("[\"get_quote\",\"place_order\"]");
      }
    }
  }

  @Test
  void aFailedReadIsTriedAgainWithinMinutesNotAtTheIntervalAndTheLogSaysSoOnceEachWay() throws Exception {
    try (StandInRemote own = new StandInRemote()) {
      own.refusing = true;
      Map<String, Object> config = config(null, "get_quote");
      config.put("readMinutes", 60);
      try (NodeHarness h = started(bridge(own.modern(), config))) {
        int refused = own.refused.get();
        h.advance(Duration.ofMinutes(1)); // the first retry, a minute after
        awaitCount(own.refused, refused + 1);
        h.advance(Duration.ofMinutes(2)); // the second, two minutes after that
        awaitCount(own.refused, refused + 2);
        own.refusing = false;
        h.advance(Duration.ofMinutes(4)); // the third works
        awaitLog(h, "can be read again");
        assertThat(names(h)).containsExactly("get_quote");
        assertThat(h.log().stream().filter(l -> !l.startsWith("node-alarm") && l.contains("could not be read")))
            .hasSize(2); // once when it began, once when it ended; the alarm's own events aside
      }
    }
  }

  @Test
  void aStartReadsAtOnceAndAnEnableWithinAMinute() throws Exception {
    try (StandInRemote own = new StandInRemote();
        NodeHarness h = started(bridge(own.modern(), config(null, "get_quote")))) {
      assertThat(h.report().toString()).contains("Offers 1 of 1 ticked tools; read ").containsPattern("\\d\\d:\\d\\d UTC");
      int lists = own.lists.get();
      h.disable();
      h.enable();
      h.advance(Duration.ofMinutes(1));
      awaitCount(own.lists, lists + 1);
    }
  }

  @Test
  void aStopEndsTheWaitBetweenTriesOfARead() throws Exception {
    try (StandInRemote own = new StandInRemote()) {
      own.unavailable = true; // 503, Retry-After 10 s: the read waits that long before its next try
      NodeHarness h = bridge(own.modern(), config(null, "get_quote")).start();
      h.advance(Duration.ofSeconds(1));
      awaitCount(own.unavailableAnswers, 1);
      h.close(); // the node stops during the wait
      awaitLog(h, "ended: the node was stopped"); // the read has ended
      assertThat(own.unavailableAnswers.get()).as("the stop ended the wait: no second try").isEqualTo(1);
    }
  }

  @Test
  void aListKeptFromAnotherAddressIsNotOfferedWhenTheNewServerCannotBeReached(@TempDir Path data) throws Exception {
    try (StandInRemote own = new StandInRemote();
        NodeHarness h = started(bridge(own.modern(), config(null, "get_quote")).pluginData(data))) {
      assertThat(names(h)).containsExactly("get_quote");
    }
    RemoteServer moved = StandInRemote.service("http://127.0.0.1:" + freePort() + "/mcp", StandInRemote.KEY);
    try (NodeHarness h = started(bridge(moved, config(null, "get_quote")).pluginData(data))) {
      assertThat(names(h)).isEmpty();
    }
  }

  @Test
  void theRetriesWaitOneTwoFourThenFiveMinutesAndStartAgainAtOneAfterAGoodRead() throws Exception {
    try (StandInRemote own = new StandInRemote()) {
      own.refusing = true;
      Map<String, Object> config = config(null, "get_quote");
      config.put("readMinutes", 60);
      try (NodeHarness h = bridge(own.modern(), config).start()) {
        h.advance(Duration.ofSeconds(1)); // the read at start, at 00:00, fails
        awaitAlarm(h, "next try by 2026-01-01 00:01 UTC");
        // the tries: at 1 (next 2 on), at 3 (next 4 on), at 7 (next 5 on, the longest), at 12 (5 on)
        int[] triesAt = {1, 3, 7, 12};
        String[] nextAfter = {"00:03", "00:07", "00:12", "00:17"};
        int minute = 0;
        for (int i = 0; i < triesAt.length; i++) {
          while (minute < triesAt[i]) {
            h.advance(Duration.ofMinutes(1));
            minute++;
          }
          awaitAlarm(h, "next try by 2026-01-01 " + nextAfter[i] + " UTC");
        }
        own.refusing = false;
        while (minute < 17) {
          h.advance(Duration.ofMinutes(1));
          minute++;
        }
        awaitLog(h, "can be read again");
        assertThat(h.alarm()).as("the alarm ends with the first good read").isNull();
        own.refusing = true;
        while (minute < 60) { // the read at the interval fails: new trouble, a minute's wait again
          h.advance(Duration.ofMinutes(1));
          minute++;
        }
        awaitAlarm(h, "next try by 2026-01-01 01:01 UTC");
      }
    }
  }

  static void awaitAlarm(NodeHarness h, String words) {
    long end = System.nanoTime() + Duration.ofSeconds(30).toNanos(); // a hang bound, not a time check
    while (h.alarm() == null || !h.alarm().text().contains(words)) {
      if (System.nanoTime() > end) {
        throw new AssertionError("No alarm with '" + words + "' in 30 s: " + (h.alarm() == null ? "none" : h.alarm().text()));
      }
      sleep();
    }
  }

  @Test
  void byHandOnlyATickedToolIsCalledAndOnlyWithArgumentsThatFit() throws Exception {
    try (NodeHarness h = started(bridge(remote.modern(), config(null, "get_quote")))) {
      org.assertj.core.api.Assertions.assertThatThrownBy(
              () -> h.trigger("{\"tool\":\"place_order\",\"arguments\":{\"symbol\":\"A\",\"quantity\":1}}"))
          .hasMessageContaining("one of the ticked tools (get_quote)");
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> h.trigger("{\"tool\":\"get_quote\",\"arguments\":{\"symbol\":7}}"))
          .hasMessageContaining("arguments.symbol must be a string");
      h.expectNothing(Duration.ofMillis(300));
    }
  }

  @Test
  void aToolThatSaysItOnlyReadsButAlsoDestroysIsMarked() {
    assertThat(McpBridge.changesThings(Protocol.JSON.readTree(
        "{\"annotations\":{\"readOnlyHint\":true,\"destructiveHint\":true}}"))).isTrue();
    assertThat(McpBridge.changesThings(Protocol.JSON.readTree("{\"annotations\":{\"readOnlyHint\":true}}"))).isFalse();
  }

  static void awaitLog(NodeHarness h, String words) {
    long end = System.nanoTime() + Duration.ofSeconds(30).toNanos(); // a hang bound, not a time check
    while (h.log().stream().noneMatch(l -> l.contains(words))) {
      if (System.nanoTime() > end) throw new AssertionError("No '" + words + "' in the log in 30 s: " + h.log());
      sleep();
    }
  }

  static void awaitCount(java.util.concurrent.atomic.AtomicInteger n, int atLeast) {
    long end = System.nanoTime() + Duration.ofSeconds(30).toNanos(); // a hang bound, not a time check
    while (n.get() < atLeast) {
      if (System.nanoTime() > end) throw new AssertionError("Count " + n.get() + ", not " + atLeast + ", in 30 s");
      sleep();
    }
  }

  private static void sleep() {
    try {
      Thread.sleep(5);
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }
  }

  @Test
  void aServerThatOpensWithInitializeIsBridgedToo() {
    try (NodeHarness h = started(bridge(StandInRemote.service(remote.legacyUrl(), StandInRemote.KEY), config("old_", "get_quote")))) {
      assertThat(names(h)).containsExactly("old_get_quote");
      assertThat(list(h).at("/result/tools/0/annotations/readOnlyHint").asBoolean()).isTrue();
    }
  }

  static int freePort() throws Exception {
    try (var s = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
      return s.getLocalPort();
    }
  }

  static String utf8(byte[] b) {
    return new String(b, StandardCharsets.UTF_8);
  }
}

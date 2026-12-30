// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.Message;
import com.modcron.node.Problem;
import com.modcron.node.Severity;
import com.modcron.testing.NodeHarness;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** MCP Call with the tool from the message an MCP Bridge made, and what changed beside it. */
class McpCallFromMessageTest {
  static StandInRemote remote;

  @BeforeAll
  static void start() throws Exception {
    remote = new StandInRemote();
  }

  @AfterAll
  static void stop() throws Exception {
    remote.close();
  }

  static NodeHarness fromMessage() {
    return NodeHarness.of(McpCall.class)
        .service("broker", remote.modern())
        .config(Map.of("server", "broker", "toolFrom", "message", "waitSeconds", 10))
        .start();
  }

  static JsonNode json(String s) {
    return Protocol.JSON.readTree(s);
  }

  @Test
  void callsTheToolTheBridgesTagNamesByItsRemoteName() {
    try (NodeHarness h = fromMessage()) {
      h.send(json("{\"symbol\":\"AAPL\"}"), Set.of("mcp-tool:get_quote", "mcp-name:broker_get_quote", "mcp-server:broker"), null);
      Message out = h.next("out");
      assertThat(out.payload().path("text").asString()).isEqualTo("Quote AAPL: 101.5");
      assertThat(out.tags()).contains("mcp-tool:get_quote"); // kept for the nodes after it
    }
  }

  @Test
  void aMessageWithoutTheBridgesTagIsRefusedInWordsAndNothingIsCalled() {
    int before = remote.calls.get();
    try (NodeHarness h = fromMessage()) {
      h.send("{\"symbol\":\"AAPL\"}");
      assertThat(h.nextError().error().what()).contains("The message names no tool", "tag mcp-tool:<name>");
    }
    assertThat(remote.calls.get()).isEqualTo(before);
  }

  @Test
  void aMessageNamingTwoToolsIsRefusedInWords() {
    try (NodeHarness h = fromMessage()) {
      h.send(json("{}"), Set.of("mcp-tool:get_quote", "mcp-tool:place_order"), null);
      assertThat(h.nextError().error().what()).contains("more than one tool");
    }
  }

  @Test
  void aBridgeOfAnotherServerIsRefusedInWordsAndNothingIsCalled() {
    int before = remote.calls.get();
    try (NodeHarness h = fromMessage()) {
      h.send(json("{\"symbol\":\"AAPL\"}"), Set.of("mcp-tool:get_quote", "mcp-server:files"), null);
      assertThat(h.nextError().error().what())
          .isEqualTo("The tool 'get_quote' was not called: the MCP Bridge took it from the MCP server 'files', and"
              + " this node calls 'broker'.");
    }
    assertThat(remote.calls.get()).isEqualTo(before);
  }

  @Test
  void aToolErrorsPayloadIsMarkedAsAToolErrorForAReplyConnector() {
    try (NodeHarness h = NodeHarness.of(McpCall.class)
        .service("broker", remote.modern())
        .config(Map.of("server", "broker", "tool", "place_order"))
        .start()) {
      h.send("{\"symbol\":\"NONE\",\"quantity\":1}");
      Message failed = h.nextError();
      assertThat(failed.payload().path("isError").asBoolean()).isTrue();
      assertThat(failed.payload().at("/content/0/text").asString()).isEqualTo("No such symbol: NONE");
      assertThat(failed.error().what()).contains("answered with an error: No such symbol: NONE");
    }
  }

  @Test
  void aNewNodeWaitsLessThanABridgeWhileASavedNodeKeepsItsSixtySeconds() throws Exception {
    Field wait = McpCall.Config.class.getRecordComponents()[4].getAnnotation(Field.class);
    assertThat(McpCall.Config.class.getRecordComponents()[4].getName()).isEqualTo("waitSeconds");
    assertThat(wait.defaultValue()).isEqualTo("60");
    assertThat(Integer.parseInt(wait.newNodeValue())).isLessThan(McpBridge.DEFAULT_WAIT_SECONDS);
    assertThat(new McpCall.Config("broker", null, "x", null, null).waitOrDefault()).isEqualTo(60);
  }

  @Test
  void aLongDescriptionIsCutInTheFormsChoicesSoAListOfManyStillFits() {
    assertThat(McpCall.choiceWords("d".repeat(5000))).hasSize(McpCall.CHOICE_WORDS).endsWith("…");
    assertThat(McpCall.choiceWords(" Short. ")).isEqualTo("Short.");
    assertThat(McpCall.choiceWords(" ")).isNull();
  }

  @Test
  void aCutNeverSplitsAnEmojiInTwo() {
    String smile = "\uD83D\uDE00"; // one emoji, two chars
    String d = "a".repeat(McpCall.CHOICE_WORDS - 2) + smile + "tail";
    String cutDown = McpCall.choiceWords(d);
    assertThat(cutDown).endsWith("…").doesNotContain("\uD83D…");
    assertThat(Character.isHighSurrogate(cutDown.charAt(cutDown.length() - 2))).isFalse();
    String alarm = McpBridge.alarmWords("b".repeat(198) + smile + "tail");
    assertThat(Character.isHighSurrogate(alarm.charAt(alarm.length() - 2))).isFalse();
    assertThat(McpCall.cut("ab" + smile, 3)).isEqualTo("ab");
  }

  // ---------------------------------------------------------------- draft checks

  static DraftView draft(Map<String, List<JsonNode>> others, List<JsonNode> members, boolean replyConnected) {
    return new DraftView() {
      @Override
      public boolean reachableDownstream(String nodeTypeId) {
        return false;
      }

      @Override
      public boolean reachableUpstream(String nodeTypeId) {
        return false;
      }

      @Override
      public boolean secretExists(String name) {
        return true;
      }

      @Override
      public boolean variableExists(String name) {
        return true;
      }

      @Override
      public boolean outputWired(String output) {
        return true;
      }

      @Override
      public boolean replyConnected() {
        return replyConnected;
      }

      @Override
      public List<JsonNode> otherConfigs(String nodeTypeId) {
        return others.getOrDefault(nodeTypeId, List.of());
      }

      @Override
      public List<JsonNode> serviceMembers() {
        return members;
      }
    };
  }

  static List<String> problems(McpBridge.Config c, DraftView d, Severity severity) {
    return new McpBridge().validate(c, d).stream().filter(p -> p.severity() == severity).map(Problem::message).toList();
  }

  static McpBridge.Config bridge(String prefix, Integer wait, String... tools) {
    return new McpBridge.Config("home", "broker", List.of(tools), prefix, wait, null);
  }

  @Test
  void mcpCallWithTheToolFromTheMessageNeedsNoToolName() {
    DraftView d = draft(Map.of(), List.of(), true);
    assertThat(new McpCall().validate(new McpCall.Config("broker", "message", null, null, null), d)).isEmpty();
    assertThat(new McpCall().validate(new McpCall.Config("broker", null, null, null, null), d))
        .extracting(Problem::message).containsExactly("Choose or type the tool's name.");
  }

  @Test
  void theBridgesOwnChecks() {
    DraftView d = draft(Map.of(), List.of(), true);
    assertThat(problems(bridge("broker_", null, "get_quote"), d, Severity.ERROR)).isEmpty();
    assertThat(problems(bridge("broker_", null, "get_quote"), d, Severity.WARNING)).isEmpty();
    assertThat(problems(bridge("ib kr", null, "get_quote"), d, Severity.ERROR)).singleElement().asString().contains("name prefix");
    assertThat(problems(bridge("p".repeat(64), null, "q".repeat(70)), d, Severity.ERROR))
        .singleElement().asString().contains("cannot be offered", "Shorten the prefix");
    assertThat(problems(bridge("", null), d, Severity.WARNING)).singleElement().asString().contains("No tool is ticked");
    assertThat(problems(bridge("", 45, "get_quote"), d, Severity.WARNING)).singleElement().asString().contains("flows listener's own wait");
    assertThat(problems(bridge("", null, "get_quote"), draft(Map.of(), List.of(), false), Severity.WARNING))
        .singleElement().asString().contains("Nothing is connected to the reply connector");
  }

  @Test
  void theSameNameOnAnotherEndpointIsAllowedSeenFromAnMcpToolAndFromABridge() {
    JsonNode bridgeElsewhere = Protocol.JSON.readTree("{\"endpoint\":\"office\",\"prefix\":\"\",\"tools\":[\"get_quote\"]}");
    JsonNode toolElsewhere = Protocol.JSON.readTree("{\"endpoint\":\"office\",\"name\":\"get_quote\"}");
    DraftView d = draft(Map.of("mcp-bridge", List.of(bridgeElsewhere), "mcp-tool", List.of(toolElsewhere)), List.of(), true);
    assertThat(problems(bridge("", null, "get_quote"), d, Severity.ERROR)).isEmpty();
    McpTool.Config tool = new McpTool.Config("home", "get_quote", "d", List.of(), null, null);
    assertThat(new McpTool().validate(tool, draft(Map.of("mcp-bridge", List.of(bridgeElsewhere)), List.of(), true)))
        .noneMatch(p -> p.severity() == Severity.ERROR);
  }

  @Test
  void aReadIntervalOfNoMinutesAndAWaitPastTheMostAreRefused() {
    DraftView d = draft(Map.of(), List.of(), true);
    McpBridge.Config never = new McpBridge.Config("home", "broker", List.of("get_quote"), "", null, 0);
    assertThat(problems(never, d, Severity.ERROR)).singleElement().asString().contains("Read the tools every 1 to");
    assertThat(problems(bridge("", 301, "get_quote"), d, Severity.ERROR)).singleElement().asString().contains("at most 300 seconds");
  }

  @Test
  void anMcpCallForTheSameServerThatWaitsAsLongAsTheBridgeIsWarnedAbout() {
    Map<String, Object> call = new HashMap<>(Map.of("server", "broker", "toolFrom", "message", "waitSeconds", 60));
    DraftView longer = draft(Map.of("mcp-call", List.of(Protocol.JSON.valueToTree(call))), List.of(), true);
    assertThat(problems(bridge("", null, "get_quote"), longer, Severity.WARNING))
        .singleElement().asString().contains("waits 60 s, not less than this bridge's 30 s", "Give the MCP Call a shorter wait");
    call.put("waitSeconds", 25);
    DraftView shorter = draft(Map.of("mcp-call", List.of(Protocol.JSON.valueToTree(call))), List.of(), true);
    assertThat(problems(bridge("", null, "get_quote"), shorter, Severity.WARNING)).isEmpty();
  }

  @Test
  void aNameAnotherNamespaceOffersOnTheEndpointIsRefusedWithoutNamingIt() {
    JsonNode elsewhere = new McpBridge().shown(bridge("x_", null, "get_quote"));
    DraftView d = draft(Map.of(), List.of(elsewhere), true);
    assertThat(problems(bridge("x_", null, "get_quote"), d, Severity.ERROR))
        .containsExactly("'x_get_quote' is offered twice on the endpoint 'home': by this node and by a node in another"
            + " namespace. Tool names are unique on an endpoint: give the bridge a name prefix, or rename the tool.");
    McpTool.Config tool = new McpTool.Config("home", "x_get_quote", "d", List.of(), null, null);
    assertThat(new McpTool().validate(tool, d).stream().map(Problem::message))
        .anyMatch(m -> m.contains("by an MCP Bridge in another namespace"));
  }
}

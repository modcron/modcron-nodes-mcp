// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static com.modcron.nodes.mcp.TestEndpoint.input;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.DraftView;
import com.modcron.node.Problem;
import com.modcron.node.Severity;
import com.modcron.testing.NodeHarness;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The MCP Tool node: its draft checks and Simulate. */
class McpToolTest {

  static DraftView draft(boolean replyConnected, List<JsonNode> others) {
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
        return others;
      }
    };
  }

  static List<String> errors(McpTool.Config c, DraftView d) {
    return new McpTool().validate(c, d).stream()
        .filter(p -> p.severity() == Severity.ERROR)
        .map(Problem::message)
        .toList();
  }

  static McpTool.Config named(String name) {
    return new McpTool.Config("home", name, "Does it.", List.of(), null, null);
  }

  @Test
  void toolNamesFollowTheSpecificationsRule() {
    DraftView d = draft(true, List.of());
    assertThat(errors(named("get_weather.v2-x"), d)).isEmpty();
    assertThat(errors(named("get weather"), d)).singleElement().asString().contains("no spaces");
    assertThat(errors(named("a".repeat(129)), d)).hasSize(1);
    assertThat(errors(named(""), d)).singleElement().asString().contains("required");
  }

  @Test
  void toolNamesAreUniqueOnAnEndpoint() {
    JsonNode sameEndpoint = Protocol.JSON.readTree("{\"endpoint\":\"home\",\"name\":\"weather\"}");
    JsonNode otherEndpoint = Protocol.JSON.readTree("{\"endpoint\":\"office\",\"name\":\"weather\"}");
    assertThat(errors(named("weather"), draft(true, List.of(sameEndpoint))))
        .singleElement()
        .asString()
        .contains("A tool named 'weather' already exists");
    assertThat(errors(named("weather"), draft(true, List.of(otherEndpoint)))).isEmpty();
  }

  @Test
  void inputsAndWaitAndFlagAreChecked() {
    var c =
        new McpTool.Config(
            "home",
            "t",
            "d",
            List.of(input("city", "string", true), input("city", "string", false), input("9x", "colour", false)),
            0,
            "not a path!");
    assertThat(errors(new McpTool.Config("home", "t", "d", List.of(), 301, null), draft(true, List.of())))
        .anyMatch(e -> e.contains("at most 300 seconds"));
    assertThat(errors(c, draft(true, List.of())))
        .anyMatch(e -> e.contains("Two inputs are called 'city'"))
        .anyMatch(e -> e.contains("'9x' is not usable"))
        .anyMatch(e -> e.contains("type 'colour'"))
        .anyMatch(e -> e.contains("at least 1 second"))
        .anyMatch(e -> e.contains("error flag"));
  }

  @Test
  void warnsWhenNothingRepliesOrTheWaitOutlastsTheListener() {
    var c = new McpTool.Config("home", "t", "d", List.of(), 45, null);
    List<String> warnings =
        new McpTool().validate(c, draft(false, List.of())).stream()
            .filter(p -> p.severity() == Severity.WARNING)
            .map(Problem::message)
            .toList();
    assertThat(warnings).anyMatch(w -> w.contains("reply connector")).anyMatch(w -> w.contains("45") || w.contains("above 30"));
  }

  @Test
  void simulateRunsTheFlowWithTypedArguments() {
    try (NodeHarness h =
        NodeHarness.of(McpTool.class)
            .service("home", TestEndpoint.settings(60, List.of()))
            .config(Map.of("endpoint", "home", "name", "weather", "description", "d",
                "inputs", List.of(Map.of("name", "city", "type", "string", "required", true, "description", "c"))))
            .simulating(true)
            .start()) {
      h.trigger("{\"city\":\"Leeds\"}");
      assertThat(h.next("out").payload().toString()).isEqualTo("{\"city\":\"Leeds\"}");
      assertThatThrownBy(() -> h.trigger("{\"town\":\"Leeds\"}")).hasMessageContaining("'city' is required");
    }
  }

  @Test
  void aNodeWithNoServiceChosenGetsOneLineAboutItFromTheDraftCheck() {
    Throwable refused =
        org.assertj.core.api.Assertions.catchThrowable(
            () -> NodeHarness.of(McpTool.class).config(Map.of("endpoint", "", "name", "t")).start());
    String said = String.valueOf(refused == null ? null : refused.getMessage());
    // the server's own line only: the node adds no second "Choose … service" of its own
    assertThat(said.split("Choose an? ", -1)).as("said once: " + said).hasSize(2);
  }
}

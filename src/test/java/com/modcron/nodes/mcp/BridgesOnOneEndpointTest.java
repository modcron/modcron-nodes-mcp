// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.modcron.node.HttpReply;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * The usual case: three MCP Bridge nodes for three MCP servers and an MCP Tool of his own, all on one
 * endpoint, in one engine. The agent sees one list; each call reaches its own bridge, naming its
 * own server. A name offered twice is refused before deploy.
 */
class BridgesOnOneEndpointTest {
  static StandInRemote one;
  static StandInRemote two;
  static StandInRemote three;

  @BeforeAll
  static void start() throws Exception {
    one = new StandInRemote();
    two = new StandInRemote();
    three = new StandInRemote();
  }

  @AfterAll
  static void stop() throws Exception {
    one.close();
    two.close();
    three.close();
  }

  /** A bridge beside the first harness: the engine's services are set on the first. */
  static NodeHarness.Builder bridge(String server, String prefix, String... tools) {
    return NodeHarness.of(McpBridge.class)
        .config(Map.of("endpoint", "home", "server", server, "prefix", prefix, "tools", List.of(tools), "waitSeconds", 1));
  }

  /** The first harness: a bridge to 'broker', with every service of the engine. */
  static NodeHarness.Builder first(String prefix, String... tools) {
    return bridge("broker", prefix, tools)
        .service("home", TestEndpoint.settings(60, List.of()))
        .service("broker", one.modern())
        .service("files", two.modern())
        .service("old", StandInRemote.service(three.legacyUrl(), StandInRemote.KEY));
  }

  static NodeHarness.Builder weather() {
    return NodeHarness.of(McpTool.class)
        .config(Map.of("endpoint", "home", "name", "weather", "description", "The weather.", "waitSeconds", 1));
  }

  @Test
  void threeBridgesAndAnMcpToolAreOneListAndEachCallReachesItsOwnBridge() {
    try (NodeHarness h = first("broker_", "get_quote", "place_order")
        .beside(bridge("files", "files_", "get_quote"))
        .beside(bridge("old", "old_", "get_quote"))
        .beside(weather())
        .start()) {
      NodeHarness files = h.beside(0);
      NodeHarness old = h.beside(1);
      NodeHarness tool = h.beside(2);
      h.advance(Duration.ofSeconds(1));
      McpBridgeTest.awaitRead(h, 1);
      McpBridgeTest.awaitRead(files, 1);
      McpBridgeTest.awaitRead(old, 1);

      assertThat(McpBridgeTest.names(h))
          .containsExactly("broker_get_quote", "broker_place_order", "files_get_quote", "old_get_quote", "weather");

      HttpReply ignored = McpBridgeTest.call(h, "files_get_quote", "{\"symbol\":\"BC\"}");
      Message m = files.next("out");
      assertThat(m.payload().toString()).isEqualTo("{\"symbol\":\"BC\"}");
      assertThat(m.tags()).contains("mcp-tool:get_quote", "mcp-name:files_get_quote", "mcp-server:files");
      assertThat(ignored.status()).isEqualTo(200);

      McpBridgeTest.call(h, "old_get_quote", "{\"symbol\":\"OLD\"}");
      assertThat(old.next("out").tags()).contains("mcp-server:old", "mcp-name:old_get_quote");

      McpBridgeTest.call(h, "broker_place_order", "{\"symbol\":\"I\",\"quantity\":2}");
      assertThat(h.next("out").tags()).contains("mcp-tool:place_order", "mcp-server:broker");

      McpBridgeTest.call(h, "weather", "{}");
      assertThat(tool.next("out").tags()).noneMatch(t -> t.startsWith("mcp-"));

      // each call reached only its own bridge
      assertThat(h.poll("out", Duration.ofMillis(200))).isNull();
      assertThat(files.poll("out", Duration.ofMillis(200))).isNull();
      assertThat(old.poll("out", Duration.ofMillis(200))).isNull();
    }
  }

  @Test
  void twoBridgesWithoutAPrefixOfferingTheSameToolAreRefusedBeforeDeployNamingTheOther() {
    assertThatThrownBy(() -> first("", "get_quote")
            .beside(bridge("files", "", "get_quote"))
            .start()
            .close())
        .hasMessageContaining("'get_quote' is offered twice on the endpoint 'home': by this node and by an MCP Bridge");
  }

  @Test
  void aBridgeToolNamedAsAnMcpToolIsRefusedBeforeDeployByBoth() {
    assertThatThrownBy(() -> first("", "weather")
            .beside(weather())
            .start()
            .close())
        .hasMessageContaining("'weather' is offered twice on the endpoint 'home': by this node and by an MCP");
  }
}

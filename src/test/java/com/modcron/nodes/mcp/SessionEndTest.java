// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.FakeService;
import com.modcron.kit.testing.FakeService.Answer;
import com.modcron.testing.NodeHarness;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Guards against a tool called twice: the session is ended after the tool has run, and a wait there
 * for another try, cut by a stop, once put the message back into the inbox.
 */
class SessionEndTest {
  private static final JsonMapper JSON = JsonMapper.builder().build();

  private final AtomicInteger opened = new AtomicInteger();
  private final AtomicInteger called = new AtomicInteger();
  private FakeService server;

  @BeforeEach
  void up() throws Exception {
    server = FakeService.start();
    server.on("POST", "/mcp", s -> {
      JsonNode asked = JSON.readTree(s.text());
      String id = asked.path("id").toString();
      return switch (asked.path("method").asString()) {
        case "initialize" -> {
          opened.incrementAndGet();
          yield result(id, "{\"protocolVersion\":\"2025-06-18\",\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"t\",\"version\":\"1\"}}")
              .header("Mcp-Session-Id", "s-" + opened.get());
        }
        case "tools/list" -> result(id, "{\"tools\":[{\"name\":\"act\",\"inputSchema\":{\"type\":\"object\"}}]}");
        case "tools/call" -> {
          called.incrementAndGet();
          yield result(id, "{\"content\":[{\"type\":\"text\",\"text\":\"done\"}]}");
        }
        default -> Answer.status(202, "");
      };
    });
  }

  private static Answer result(String id, String result) {
    return Answer.json("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":" + result + "}");
  }

  @AfterEach
  void down() {
    server.close();
  }

  private void theResultLeavesAndEachSessionIsEndedInOneTry() {
    RemoteServer at = new RemoteServer(server.base() + "/mcp", null, null, "initialize");
    try (NodeHarness h = NodeHarness.of(McpCall.class).config(Map.of("server", "mcp", "tool", "act")).service("mcp", at).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().path("text").asString()).isEqualTo("done");
    }
    assertThat(called.get()).isEqualTo(1);
    assertThat(opened.get()).isPositive();
    assertThat(server.seen("DELETE", "/mcp")).as("one try for each session").hasSize(opened.get());
  }

  @Test
  void aServerThatAsksToWaitIsNotAskedAgain() {
    server.on("DELETE", "/mcp", s -> Answer.status(429, "").header("Retry-After", "1"));
    theResultLeavesAndEachSessionIsEndedInOneTry();
  }

  @Test
  void aGatewayErrorIsNotTriedAgain() {
    server.on("DELETE", "/mcp", s -> Answer.status(503, ""));
    theResultLeavesAndEachSessionIsEndedInOneTry();
  }

  @Test
  void aSessionThatEndsIsEndedOnce() {
    server.on("DELETE", "/mcp", s -> Answer.status(200, ""));
    theResultLeavesAndEachSessionIsEndedInOneTry();
  }
}

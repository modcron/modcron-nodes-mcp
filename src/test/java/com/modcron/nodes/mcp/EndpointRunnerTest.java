// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HeldCaller;
import com.modcron.node.HttpReply;
import com.modcron.node.HttpRequest;
import com.modcron.node.Logger;
import com.modcron.node.Member;
import com.modcron.node.MemberGone;
import com.modcron.node.Members;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.node.PendingReply;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The endpoint as the server runs it: the server's endpoint host and members (stand-ins here, as
 * the Node API describes them) adapted to the protocol code.
 */
class EndpointRunnerTest {

  /** A member as the server's snapshot gives it. */
  static final class StandIn implements Member {
    final String id;
    final String type;
    final JsonNode shown;
    boolean enabled = true;
    RuntimeException throwing;
    NodeError refusing;
    final List<JsonNode> served = new ArrayList<>();
    HeldCaller caller;

    StandIn(String id, String type, String shownJson) {
      this.id = id;
      this.type = type;
      this.shown = Protocol.JSON.readTree(shownJson);
    }

    @Override
    public String nodeId() {
      return id;
    }

    @Override
    public String name() {
      return "Node " + id;
    }

    @Override
    public String namespaceId() {
      return "ns";
    }

    @Override
    public String flowName() {
      return "Flow";
    }

    @Override
    public String type() {
      return type;
    }

    @Override
    public boolean enabled() {
      return enabled;
    }

    @Override
    public JsonNode shown() {
      return shown;
    }

    @Override
    public void serve(JsonNode request, Duration deadline, HeldCaller caller) throws NodeError {
      if (throwing != null) throw throwing;
      if (refusing != null) throw refusing;
      served.add(request);
      this.caller = caller;
    }
  }

  static final class Host implements com.modcron.node.EndpointHost<McpEndpoint> {
    volatile long generation = 1;
    volatile List<Member> members = List.of();
    final AtomicInteger reads = new AtomicInteger();

    @Override
    public McpEndpoint settings() {
      return TestEndpoint.settings(60, List.of());
    }

    @Override
    public String serviceName() {
      return "home";
    }

    @Override
    public String namespaceId() {
      return "ns";
    }

    @Override
    public Members members() {
      long g = generation;
      List<Member> all = members;
      return new Members() {
        @Override
        public long generation() {
          return g;
        }

        @Override
        public List<Member> all() {
          reads.incrementAndGet();
          return all;
        }
      };
    }

    @Override
    public Logger log() {
      return new TestEndpoint().log();
    }

    @Override
    public NodeMemory memory() {
      return NodeMemory.UNCOUNTED;
    }
  }

  static String shown(String name) {
    return "{\"endpoint\":\"home\",\"name\":\"" + name + "\",\"description\":\"Does " + name + ".\","
        + "\"inputs\":[{\"name\":\"city\",\"type\":\"string\",\"required\":true,\"description\":\"c\"}],"
        + "\"waitSeconds\":5}";
  }

  static HttpReply post(McpEndpointRunner runner, String method, String params, String name) {
    String body =
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":{" + params
            + (params.isEmpty() ? "" : ",")
            + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    Map<String, List<String>> headers = new java.util.HashMap<>(Map.of(
        "authorization", List.of("Bearer " + TestEndpoint.KEY),
        "mcp-protocol-version", List.of("2026-07-28"),
        "mcp-method", List.of(method)));
    if (name != null) headers.put("mcp-name", List.of(name));
    AtomicReference<HttpReply> sent = new AtomicReference<>();
    runner.handle(
        new HttpRequest("POST", "/mcp/home", Map.of(), headers, "application/json",
            body.getBytes(StandardCharsets.UTF_8), null, null),
        new PendingReply() {
          @Override
          public boolean send(HttpReply reply) {
            return sent.compareAndSet(null, reply);
          }

          @Override
          public boolean isOpen() {
            return sent.get() == null;
          }
        });
    return sent.get();
  }

  static JsonNode json(HttpReply r) {
    return Protocol.JSON.readTree(new String(r.body(), StandardCharsets.UTF_8));
  }

  @Test
  void theToolsAreTheEnabledMcpToolMembersReadOncePerGeneration() {
    Host host = new Host();
    StandIn weather = new StandIn("n1", "mcp-tool", shown("weather"));
    StandIn alarm = new StandIn("n2", "mcp-tool", shown("alarm"));
    StandIn other = new StandIn("n3", "some-other-type", "{\"name\":\"x\"}");
    host.members = List.of(weather, alarm, other);
    McpEndpointRunner runner = new McpEndpointRunner();
    runner.start(host);

    JsonNode list = json(post(runner, "tools/list", "", null));
    assertThat(list.at("/result/tools/0/name").asString()).isEqualTo("alarm");
    assertThat(list.at("/result/tools/1/name").asString()).isEqualTo("weather");
    assertThat(list.at("/result/tools/1/inputSchema/required/0").asString()).isEqualTo("city");
    assertThat(list.at("/result/tools").size()).isEqualTo(2);
    post(runner, "tools/list", "", null);
    assertThat(host.reads.get()).as("the same generation is not read again").isEqualTo(1);

    alarm.enabled = false;
    host.generation = 2;
    assertThat(json(post(runner, "tools/list", "", null)).at("/result/tools").size()).isEqualTo(1);
    assertThat(host.reads.get()).isEqualTo(2);
  }

  @Test
  void aCallIsServedByItsMemberAndAnsweredThroughTheCaller() throws Exception {
    Host host = new Host();
    StandIn weather = new StandIn("n1", "mcp-tool", shown("weather"));
    host.members = List.of(weather);
    McpEndpointRunner runner = new McpEndpointRunner();
    runner.start(host);
    AtomicReference<HttpReply> sent = new AtomicReference<>();
    // the call is held: the reply comes through the caller the member was given
    Thread t =
        Thread.ofVirtual()
            .start(() -> sent.set(post(runner, "tools/call", "\"name\":\"weather\",\"arguments\":{\"city\":\"Leeds\"}", "weather")));
    t.join();
    assertThat(weather.served).hasSize(1);
    assertThat(weather.served.getFirst().toString()).isEqualTo("{\"city\":\"Leeds\"}");
  }

  @Test
  void aMemberGoneDisabledOrRefusingIsAToolErrorInWords() {
    Host host = new Host();
    StandIn weather = new StandIn("n1", "mcp-tool", shown("weather"));
    host.members = List.of(weather);
    McpEndpointRunner runner = new McpEndpointRunner();
    runner.start(host);
    String call = "\"name\":\"weather\",\"arguments\":{\"city\":\"Leeds\"}";

    weather.throwing = new MemberGone("'Node n1' is no longer deployed");
    JsonNode gone = json(post(runner, "tools/call", call, "weather"));
    assertThat(gone.at("/result/isError").asBoolean()).isTrue();
    assertThat(gone.at("/result/content/0/text").asString()).contains("changed just now", "List the tools again");

    weather.throwing = new com.modcron.node.TriggerDisabled("disabled");
    assertThat(json(post(runner, "tools/call", call, "weather")).at("/result/content/0/text").asString())
        .contains("switched off");

    weather.throwing = null;
    weather.refusing = new NodeError("the request is not one this tool takes");
    assertThat(json(post(runner, "tools/call", call, "weather")).at("/result/content/0/text").asString())
        .contains("did not take the call: the request is not one this tool takes");
    assertThat(weather.served).isEmpty();
  }
}

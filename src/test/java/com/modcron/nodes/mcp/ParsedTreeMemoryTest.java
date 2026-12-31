// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.Attachment;
import com.modcron.node.HeldCaller;
import com.modcron.node.HttpReply;
import com.modcron.node.HttpRequest;
import com.modcron.node.Logger;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import com.modcron.node.PendingReply;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The costliest request to parse, a tool call whose arguments are many small objects (a tree of
 * about 24 times its text): each call's text and parsed tree are under a reservation of the
 * endpoint's working memory from before the parse until the call ends, so with room for two such
 * calls a third is refused in words, never parsed.
 */
class ParsedTreeMemoryTest {

  /** Working memory of a fixed size: a reservation that does not fit is refused. */
  static final class Fixed implements NodeMemory {
    final long capacity;
    final AtomicLong held = new AtomicLong();
    final List<Long> granted = new CopyOnWriteArrayList<>();

    Fixed(long capacity) {
      this.capacity = capacity;
    }

    @Override
    public MemoryLease reserve(long bytes) {
      synchronized (this) {
        if (held.get() + bytes > capacity) throw new Overloaded("no room");
        held.addAndGet(bytes);
      }
      granted.add(bytes);
      return new MemoryLease() {
        private boolean closed;

        @Override
        public long bytes() {
          return bytes;
        }

        @Override
        public void grow(long more) {}

        @Override
        public Attachment attachment(String name, String type, byte[] b) {
          throw new UnsupportedOperationException();
        }

        @Override
        public synchronized void close() {
          if (!closed) held.addAndGet(-bytes);
          closed = true;
        }
      };
    }

    @Override
    public MemoryLease reserve(long bytes, Duration wait) {
      return reserve(bytes);
    }
  }

  /** One tool whose flow keeps each call running until the test ends it. */
  static final class Objects implements EndpointHost {
    final Fixed memory;
    final List<HeldCaller> running = new CopyOnWriteArrayList<>();

    Objects(long capacity) {
      memory = new Fixed(capacity);
    }

    @Override
    public McpEndpoint settings() {
      return TestEndpoint.settings(100_000, List.of());
    }

    @Override
    public NodeMemory memory() {
      return memory;
    }

    @Override
    public Logger log() {
      return new TestEndpoint().log();
    }

    @Override
    public List<ToolMember> members() {
      return List.of(
          new ToolMember() {
            @Override
            public String nodeId() {
              return "n1";
            }

            @Override
            public String nodeName() {
              return "Objects";
            }

            @Override
            public McpTool.Config config() {
              return TestEndpoint.tool("objects", 30, TestEndpoint.input("items", "array", true));
            }

            @Override
            public boolean enabled() {
              return true;
            }

            @Override
            public void call(JsonNode arguments, Duration deadline, HeldCaller c) {
              running.add(c);
            }
          });
    }
  }

  static String objectsCall(int chars) {
    StringBuilder items = new StringBuilder();
    while (items.length() < chars) items.append(items.isEmpty() ? "{\"a\":1}" : ",{\"a\":1}");
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"objects\","
        + "\"arguments\":{\"items\":[" + items + "]},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":"
        + "\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
  }

  static AtomicReference<HttpReply> send(McpServer mcp, String body) {
    AtomicReference<HttpReply> sent = new AtomicReference<>();
    mcp.handle(
        new HttpRequest(
            "POST",
            "/mcp/home",
            Map.of(),
            Map.of(
                "authorization", List.of("Bearer " + TestEndpoint.KEY),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/call"),
                "mcp-name", List.of("objects")),
            "application/json",
            body.getBytes(StandardCharsets.UTF_8),
            null,
            null),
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
    return sent;
  }

  @Test
  void twoCallsOfManySmallObjectsAreHeldUnderTheirReservationsAndAThirdIsRefusedInWords() throws Exception {
    String body = objectsCall(900 * 1024);
    long perCall = MemoryEstimateOf.request(body);
    // room for two such calls and most of a third
    Objects host = new Objects(perCall * 2 + perCall / 2);
    McpServer mcp = new McpServer(host);

    List<AtomicReference<HttpReply>> answers = new ArrayList<>();
    for (int i = 0; i < 3; i++) answers.add(send(mcp, body));

    assertThat(host.running).as("two calls reached the flow").hasSize(2);
    assertThat(answers.get(0).get()).as("the first is running").isNull();
    assertThat(answers.get(1).get()).as("the second is running").isNull();
    HttpReply third = answers.get(2).get();
    assertThat(third.status()).isEqualTo(503);
    assertThat(new String(third.body(), StandardCharsets.UTF_8)).contains("short of memory");
    // each running call's text and tree are under its own reservation, at least what the tree costs
    assertThat(host.memory.granted).hasSize(2).allSatisfy(g -> assertThat(g).isGreaterThanOrEqualTo(perCall));
    assertThat(host.memory.held.get()).isEqualTo(host.memory.granted.get(0) + host.memory.granted.get(1));

    for (HeldCaller c : host.running) c.answer(TestEndpoint.message("\"ok\""));
    assertThat(host.memory.held.get()).as("given back once the calls ended").isZero();
  }

  /** What a request's text and tree cost, as the endpoint counts them. */
  static final class MemoryEstimateOf {
    static long request(String body) {
      return com.modcron.node.MemoryEstimate.text(body.length()) + TreeCost.of(body);
    }
  }
}

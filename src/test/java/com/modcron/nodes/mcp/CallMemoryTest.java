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
import com.modcron.node.PendingReply;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * A tool call's working memory (the request's text and parsed tree, the arguments among them) is
 * held while the flow runs, and given back once the call ends: by its reply, by the wait running
 * out, or by the call being unable to finish.
 */
class CallMemoryTest {

  /** Counts what is held. */
  static final class Counting implements NodeMemory {
    final AtomicLong held = new AtomicLong();
    volatile long refuseOver = Long.MAX_VALUE;

    @Override
    public MemoryLease reserve(long bytes) {
      if (bytes > refuseOver && held.get() > 0) throw new com.modcron.node.Overloaded("no room");
      held.addAndGet(bytes);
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

  /** An endpoint with one tool whose node keeps the caller it is given, as the engine does. */
  static final class OneTool implements EndpointHost {
    final Counting memory = new Counting();
    final AtomicReference<HeldCaller> caller = new AtomicReference<>();

    @Override
    public McpEndpoint settings() {
      return TestEndpoint.settings(60, List.of());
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
              return "Weather";
            }

            @Override
            public McpTool.Config config() {
              return TestEndpoint.tool("weather", null, TestEndpoint.input("city", "string", true));
            }

            @Override
            public boolean enabled() {
              return true;
            }

            @Override
            public void call(JsonNode arguments, Duration deadline, HeldCaller c) {
              caller.set(c);
            }
          });
    }
  }

  static void calledWhileTheFlowRuns(Consumer<HeldCaller> end) {
    calledWhileTheFlowRunsAnd(new OneTool(), end, text -> {});
  }

  static void calledWhileTheFlowRunsAnd(OneTool host, Consumer<HeldCaller> end, Consumer<String> answerText) {
    McpServer mcp = new McpServer(host);
    AtomicReference<HttpReply> sent = new AtomicReference<>();
    String body =
        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"weather\","
            + "\"arguments\":{\"city\":\"Leeds\"},\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":"
            + "\"2026-07-28\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    mcp.handle(
        new HttpRequest(
            "POST",
            "/mcp/home",
            Map.of(),
            Map.of(
                "authorization", List.of("Bearer " + TestEndpoint.KEY),
                "mcp-protocol-version", List.of("2026-07-28"),
                "mcp-method", List.of("tools/call"),
                "mcp-name", List.of("weather")),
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
    assertThat(host.caller.get()).as("the node has the call").isNotNull();
    assertThat(sent.get()).as("not answered yet").isNull();
    assertThat(host.memory.held.get())
        .as("the request's text and tree are held while the flow runs")
        .isGreaterThanOrEqualTo(body.length());
    end.accept(host.caller.get());
    assertThat(sent.get()).as("answered").isNotNull();
    assertThat(host.memory.held.get()).as("given back once the call ended").isZero();
    answerText.accept(
        Protocol.JSON.readTree(sent.get().body()).at("/result/content/0/text").asString(""));
  }

  @Test
  void heldUntilTheReplyThenGivenBack() {
    calledWhileTheFlowRuns(
        c -> {
          try {
            c.answer(TestEndpoint.message("\"Sunny\""));
          } catch (com.modcron.node.NodeError e) {
            throw new AssertionError(e);
          }
        });
  }

  @Test
  void heldUntilTheWaitRunsOutThenGivenBack() {
    calledWhileTheFlowRuns(HeldCaller::timedOut);
  }

  @Test
  void heldUntilTheCallCannotFinishThenGivenBack() {
    calledWhileTheFlowRuns(c -> c.gone("the node was removed"));
  }

  @Test
  void aCallThatRanButCannotBeAnsweredSaysItMayHaveDoneItsWork() {
    // the flow ran; its reply is larger than the memory left, or the call was stopped meanwhile
    OneTool host = new OneTool();
    String[] gone = {null};
    calledWhileTheFlowRunsAnd(
        host,
        c -> {
          host.memory.refuseOver = 1;
          try {
            c.answer(TestEndpoint.message("\"" + "r".repeat(100_000) + "\""));
          } catch (com.modcron.node.NodeError e) {
            throw new AssertionError(e);
          }
        },
        text -> gone[0] = text);
    assertThat(gone[0]).contains("ran, but its result", "check before calling it again").doesNotContain("Try again");
    OneTool other = new OneTool();
    calledWhileTheFlowRunsAnd(other, c -> c.gone("stopped"), text -> gone[0] = text);
    assertThat(gone[0]).contains("may have done part of its work", "Check before calling it again");
  }
}

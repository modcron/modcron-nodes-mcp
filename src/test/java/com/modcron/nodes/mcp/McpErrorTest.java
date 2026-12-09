// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.ErrorRecord;
import com.modcron.node.Message;
import com.modcron.testing.NodeHarness;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** MCP Error: a failed message becomes a tool error in words. */
class McpErrorTest {

  @Test
  void theDefaultTextNamesTheFailingNodeAndItsWords() {
    Message failed = withError(TestEndpoint.message("{\"city\":\"Leeds\"}"), "Fetch forecast", "answered 503");
    assertThat(McpError.render(McpError.DEFAULT_TEMPLATE, failed)).isEqualTo("Fetch forecast failed: answered 503");
  }

  @Test
  void theOutputIsAToolErrorTheToolRelaysAsOne() {
    try (NodeHarness h = NodeHarness.of(Registered.Error.class).config(Map.of("text", "No forecast for {{payload.city}}")).start()) {
      h.send("{\"city\":\"Leeds\"}");
      Message out = h.next("out");
      assertThat(out.payload().toString())
          .isEqualTo("{\"content\":[{\"type\":\"text\",\"text\":\"No forecast for Leeds\"}],\"isError\":true}");
      var result = ToolResults.fromReply(out, null);
      assertThat(result.path("isError").asBoolean()).isTrue();
      assertThat(result.at("/content/0/text").asString()).isEqualTo("No forecast for Leeds");
    }
  }

  @Test
  void aMessageWithoutAnErrorStillGivesWords() {
    try (NodeHarness h = NodeHarness.of(Registered.Error.class).start()) {
      h.send("{}");
      assertThat(h.next("out").payload().at("/content/0/text").asString()).isEqualTo(McpError.FALLBACK);
    }
  }

  /** A message as it leaves a node's error output. */
  static Message withError(Message m, String node, String what) {
    ErrorRecord e = new ErrorRecord("n1", node, what, false, Instant.EPOCH);
    return (Message)
        java.lang.reflect.Proxy.newProxyInstance(
            Message.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (proxy, method, args) -> {
              if (method.getName().equals("error") && (args == null || args.length == 0)) return e;
              if (method.getName().equals("valueAt")) {
                return com.modcron.node.Path.parse((String) args[0]).read((Message) proxy);
              }
              try {
                return method.invoke(m, args);
              } catch (java.lang.reflect.InvocationTargetException x) {
                throw x.getCause();
              }
            });
  }
}

package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.node.HeldCaller;
import com.modcron.node.Message;
import com.modcron.node.OutputInfo;
import com.modcron.node.TriggerHost;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The endpoint hands a tool the arguments' tree of the request as it is, not a copy, and counts it
 * as the flow's message from then on (Node API 0.23: the request handed to a member is the
 * caller's own). So the MCP Tool must send that tree on as it came, and change nothing in it.
 */
class McpToolHandsOnTest {

  static final JsonMapper JSON = JsonMapper.builder().build();

  /** A message whose payload is the given tree; nothing else of it is read here. */
  static Message message(JsonNode payload) {
    return (Message)
        Proxy.newProxyInstance(
            McpToolHandsOnTest.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (proxy, method, args) -> {
              if (method.getName().equals("payload")) return payload;
              throw new UnsupportedOperationException("not in this test: " + method);
            });
  }

  /** A host with the tool's one output that keeps what the tool sends on held. */
  @SuppressWarnings("unchecked")
  static TriggerHost<McpTool.Config> host(AtomicReference<Message> sent) {
    return (TriggerHost<McpTool.Config>)
        Proxy.newProxyInstance(
            McpToolHandsOnTest.class.getClassLoader(),
            new Class<?>[] {TriggerHost.class},
            (proxy, method, args) ->
                switch (method.getName()) {
                  case "outputs" -> List.of(new OutputInfo("out", true, List.of()));
                  case "newMessage" -> message((JsonNode) args[0]);
                  case "emitHeld" -> {
                    sent.set((Message) args[1]);
                    yield null;
                  }
                  default ->
                      throw new UnsupportedOperationException("not in this test: " + method);
                });
  }

  static final HeldCaller NOBODY =
      new HeldCaller() {
        @Override
        public Answered answer(Message m) {
          return new Answered(200, 0);
        }

        @Override
        public Answered timedOut() {
          return new Answered(504, 0);
        }

        @Override
        public Answered gone(String why) {
          return new Answered(0, -1);
        }
      };

  @Test
  void aCallsArgumentsGoOnAsTheyCameTheSameTreeWithNothingChanged() throws Exception {
    JsonNode arguments =
        JSON.readTree(
            "{\"city\":\"Hamburg\",\"days\":3,\"where\":{\"lat\":53.55,\"tags\":[\"port\"]}}");
    JsonNode before = arguments.deepCopy();
    AtomicReference<Message> sent = new AtomicReference<>();

    new McpTool().serve(host(sent), arguments, Duration.ofSeconds(5), NOBODY);

    assertThat(sent.get().payload()).as("the arguments go on as they came").isSameAs(arguments);
    assertThat(arguments).as("nothing in the arguments is changed").isEqualTo(before);
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.Logger;
import com.modcron.node.Message;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import com.modcron.node.TriggerDisabled;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import tools.jackson.databind.JsonNode;

/**
 * A stand-in for the server's side of an endpoint: settings, the tool nodes that name it, and the
 * engine's handling of a held caller (exactly once: the reply, the deadline, or gone). Each tool's
 * flow is a function from the arguments to the reply message, or null for no reply.
 */
final class TestEndpoint implements EndpointHost {
  static final String KEY = "a-long-random-test-key";

  private static final ScheduledExecutorService TIMER =
      Executors.newSingleThreadScheduledExecutor(r -> Thread.ofPlatform().daemon().unstarted(r));

  /** Messages as the engine makes them, for replies. */
  private static NodeHarness messages;

  static synchronized Message message(String payloadJson) {
    if (messages == null) {
      messages = NodeHarness.of(McpError.class).start();
    }
    return messages.message(payloadJson);
  }

  static McpEndpoint settings(int callsPerMinute, List<String> origins) {
    return new McpEndpoint("/mcp/home", null, "Home", "Tools for the house.", KEY, origins, callsPerMinute);
  }

  volatile McpEndpoint settings = settings(60, List.of());
  final List<Member> members = new CopyOnWriteArrayList<>();
  final List<String> log = new CopyOnWriteArrayList<>();

  @Override
  public McpEndpoint settings() {
    return settings;
  }

  @Override
  public List<ToolMember> members() {
    return new ArrayList<>(members);
  }

  /** The bridges' remote tools, made afresh at each request (as the server's adapter does). */
  volatile java.util.function.Supplier<List<OfferedTool>> bridges = List::of;

  @Override
  public List<OfferedTool> bridged() {
    return bridges.get();
  }

  volatile NodeMemory memory = NodeMemory.UNCOUNTED;

  @Override
  public NodeMemory memory() {
    return memory;
  }

  @Override
  public Logger log() {
    return new Logger() {
      @Override
      public void debug(String message) {
        log.add(message);
      }

      @Override
      public void info(String message) {
        log.add(message);
      }

      @Override
      public void warn(String message) {
        log.add(message);
      }

      @Override
      public void error(String message, Throwable cause) {
        log.add(message + (cause == null ? "" : ": " + cause));
      }
    };
  }

  /** Deploys a tool node: it is offered from now on. */
  Member deploy(McpTool.Config config, Function<JsonNode, Message> flow) {
    Member m = new Member("node-" + members.size(), "Tool " + config.name(), config, flow);
    members.add(m);
    return m;
  }

  void undeploy(Member m) {
    members.remove(m);
  }

  static McpTool.Config tool(String name, Integer waitSeconds, McpTool.Input... inputs) {
    return new McpTool.Config("home", name, "Does " + name + ".", List.of(inputs), waitSeconds, null);
  }

  static McpTool.Input input(String name, String type, boolean required) {
    return new McpTool.Input(name, type, required, "The " + name + ".");
  }

  /** One deployed tool node. */
  static final class Member implements ToolMember {
    private final String id;
    private final String name;
    private final McpTool.Config config;
    private final Function<JsonNode, Message> flow;
    volatile boolean enabled = true;
    volatile boolean overloaded;
    volatile RuntimeException throwing;
    final AtomicInteger calls = new AtomicInteger();
    final List<JsonNode> arguments = new CopyOnWriteArrayList<>();

    /**
     * Whether {@link #arguments} keeps each call's arguments, for assertions. A test with many large
     * calls turns it off: kept, every call's parsed tree stays on the heap after its call ended.
     */
    volatile boolean keepsArguments = true;

    Member(String id, String name, McpTool.Config config, Function<JsonNode, Message> flow) {
      this.id = id;
      this.name = name;
      this.config = config;
      this.flow = flow;
    }

    @Override
    public String nodeId() {
      return id;
    }

    @Override
    public String nodeName() {
      return name;
    }

    @Override
    public McpTool.Config config() {
      return config;
    }

    @Override
    public boolean enabled() {
      return enabled;
    }

    @Override
    public void call(JsonNode args, Duration deadline, HeldCaller caller) {
      if (!enabled) throw new TriggerDisabled("disabled");
      if (overloaded) throw new Overloaded("backed up");
      if (throwing != null) throw throwing;
      calls.incrementAndGet();
      if (keepsArguments) arguments.add(args);
      AtomicBoolean done = new AtomicBoolean();
      TIMER.schedule(
          () -> {
            if (done.compareAndSet(false, true)) caller.timedOut();
          },
          deadline.toMillis(),
          TimeUnit.MILLISECONDS);
      Thread.ofVirtual()
          .start(
              () -> {
                Message reply = flow.apply(args);
                if (reply != null && done.compareAndSet(false, true)) {
                  try {
                    caller.answer(reply);
                  } catch (Exception e) {
                    caller.gone(e.getMessage());
                  }
                }
              });
    }
  }
}

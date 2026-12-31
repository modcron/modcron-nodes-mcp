// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.kit.testing.SmallServer;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.NodeType;
import com.modcron.node.NoConfig;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.ProcessNode;
import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;

/**
 * Two endpoints on the smallest server at once (run in a 128 MB JVM of their own by {@link
 * LimitTest}, the agents in the test's JVM), each
 * hit by a burst of calls at the request cap, calls of ~900 KiB of small objects (the costliest to
 * parse) and calls whose results are megabytes: every call
 * ends in a result or a refusal in words, and the JVM never runs out of memory. The endpoints
 * reserve working memory from a real engine sized as a server sizes it for this heap.
 */
public final class TwoEndpointsAtTheLimit {

  /** Hands the test the working memory a node gets on this server. */
  @NodeType(id = "mcp-test-memory-probe", name = "Memory probe", category = "general")
  public static final class MemoryProbe implements ProcessNode<NoConfig> {
    static final Map<String, NodeMemory> MEMORY = new ConcurrentHashMap<>();

    @Override
    public void start(NodeHost<NoConfig> host) {
      MEMORY.put(host.node().id(), host.memory());
    }

    @Override
    public Outputs onMessage(Message in, NodeHost<NoConfig> host) {
      return Outputs.none();
    }
  }

  static final int CALLS = Integer.getInteger("calls", 40);
  static final int OBJECT_CALLS = Integer.getInteger("objects", 8);
  static final int LARGE_RESULTS = Integer.getInteger("large", 8);
  static final int ARGUMENT_CHARS = 900 * 1024;
  /** The large tool's result, in characters; the server side reads it as -DresultChars. */
  static final int RESULT_CHARS = Integer.getInteger("resultChars", 3 * 1024 * 1024);

  /**
   * The server side, run in the 128 MB JVM: starts the two endpoints, prints their addresses
   * ("url ..."), and runs until its input ends. The agents are in another process ({@link #burst}),
   * as they would be: a client in this JVM would hold what it sends and gets, uncounted.
   */
  public static void main(String[] args) throws Exception {
    try (SmallServer server = SmallServer.start(MemoryProbe.class)) {
      server.node("a", "mcp-test-memory-probe", Map.of());
      server.node("b", "mcp-test-memory-probe", Map.of());
      server.deploy();
      long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
      while (MemoryProbe.MEMORY.size() < 2 && System.nanoTime() < until) Thread.sleep(50);
      if (MemoryProbe.MEMORY.size() < 2) fail("the probes did not start");
      System.out.println("working memory: " + (server.workBytes() >> 20) + " MB");

      JsonNode large = Protocol.NODES.stringNode("r".repeat(RESULT_CHARS));
      List<HttpFront> fronts = new ArrayList<>();
      HttpFront.InFlight listener = HttpFront.InFlight.forHeap(); // both on one listener
      for (String id : List.of("a", "b")) {
        TestEndpoint e = new TestEndpoint();
        e.settings = TestEndpoint.settings(100_000, List.of());
        e.memory = MemoryProbe.MEMORY.get(id);
        // the members keep no arguments: kept, each call's tree would outlive its call
        e.deploy(TestEndpoint.tool("echo", 30, TestEndpoint.input("text", "string", true)), a -> reply(a)).keepsArguments = false;
        e.deploy(TestEndpoint.tool("large", 30), a -> reply(large)).keepsArguments = false;
        e.deploy(TestEndpoint.tool("objects", 30, TestEndpoint.input("items", "array", true)), a -> reply(Protocol.NODES.stringNode("ok")))
            .keepsArguments = false;
        HttpFront f = new HttpFront(new McpServer(e), listener);
        fronts.add(f);
        System.out.println("url " + f.url());
      }
      System.out.flush();
      System.in.transferTo(java.io.OutputStream.nullOutputStream()); // until the agents are done
      fronts.forEach(HttpFront::close);
    }
    System.exit(0); // the listeners' threads would keep the JVM
  }

  /**
   * The agents, in the test's own JVM: a burst at both endpoints at once, then one call each once
   * the burst is over. Returns what went wrong, or null.
   */
  static String burst(List<String> urls) throws Exception {
    return burst(urls, CALLS, OBJECT_CALLS, LARGE_RESULTS, ARGUMENT_CHARS);
  }

  /**
   * As {@link #burst(List)}, with this many calls of each kind at each endpoint, and arguments of
   * this many characters.
   */
  static String burst(List<String> urls, int calls, int objectCalls, int largeResults, int argumentChars)
      throws Exception {
    HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    byte[] echo = call("echo", "{\"text\":\"" + "t".repeat(argumentChars) + "\"}");
    byte[] big = call("large", "{}");
    // the costliest shape to parse: small objects, a tree of about 24 times its text
    StringBuilder items = new StringBuilder("{\"items\":[");
    while (items.length() < argumentChars) items.append(items.length() > 10 ? ",{\"a\":1}" : "{\"a\":1}");
    byte[] objects = call("objects", items.append("]}").toString());
    List<CompletableFuture<String>> answers = new ArrayList<>();
    for (String url : urls) {
      for (int i = 0; i < calls; i++) answers.add(send(http, url, echo, "echo"));
      for (int i = 0; i < largeResults; i++) answers.add(send(http, url, big, "large"));
      for (int i = 0; i < objectCalls; i++) answers.add(send(http, url, objects, "objects"));
    }
    AtomicInteger results = new AtomicInteger();
    AtomicInteger toolErrors = new AtomicInteger();
    AtomicInteger refused = new AtomicInteger();
    AtomicInteger listenerRefused = new AtomicInteger();
    java.util.Set<String> toolErrorWords = new java.util.TreeSet<>();
    for (CompletableFuture<String> a : answers) {
      String head = a.get();
      if (head.startsWith("200 ") && head.contains("\"isError\":true")) {
        toolErrors.incrementAndGet();
        int t = head.indexOf("\"text\":\"");
        if (t >= 0) toolErrorWords.add(head.substring(t + 8, Math.min(head.length(), t + 90)));
      }
      else if (head.startsWith("200 ") && head.contains("\"result\"")) results.incrementAndGet();
      else if (head.startsWith("503 ") && head.contains("short of memory")) refused.incrementAndGet();
      else if (head.startsWith("503 ")) listenerRefused.incrementAndGet(); // the listener's budget
      else return "an answer without words: " + head;
    }
    System.out.println(
        answers.size() + " calls: " + results + " results, " + toolErrors + " tool errors in words, "
            + refused + " refused in words, " + listenerRefused + " refused by the listener's budget");
    toolErrorWords.forEach(w -> System.out.println("  tool error: " + w));
    // the burst over, the server is quiet: a call gets its result
    for (String url : urls) {
      String after = send(http, url, echo, "echo").get();
      if (!after.startsWith("200 ") || after.contains("\"isError\":true")) {
        return "after the burst, a call got no result: " + after;
      }
    }
    System.out.println("after the burst, a call on each endpoint got its result");
    return null;
  }

  static byte[] call(String tool, String arguments) {
    String meta =
        "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}";
    return ("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + tool
            + "\",\"arguments\":" + arguments + "," + meta + "}}")
        .getBytes(StandardCharsets.UTF_8);
  }

  /** Sends a call; the answer's status and first bytes, the rest read and let go. */
  static CompletableFuture<String> send(HttpClient http, String url, byte[] body, String tool) {
    HttpRequest r =
        HttpRequest.newBuilder(URI.create(url))
            .header("Authorization", "Bearer " + TestEndpoint.KEY)
            .header("Content-Type", "application/json")
            .header("MCP-Protocol-Version", "2026-07-28")
            .header("Mcp-Method", "tools/call")
            .header("Mcp-Name", tool)
            .timeout(Duration.ofSeconds(120))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body))
            .build();
    return http.sendAsync(
            r, info -> HttpResponse.BodySubscribers.fromSubscriber(new Head(), Head::text))
        .thenApply(
            resp -> {
              String h = resp.body();
              // a large result starts with its text; the tool error flag sits at its end
              if (h.contains("\"text\":\"rrrr")) h += " (large result) \"result\"";
              return resp.statusCode() + " " + h;
            })
        .exceptionally(e -> "failed " + e);
  }

  /**
   * Reads an answer as it arrives and keeps only its first bytes: the test's client must not hold
   * the answers it gets, or it, not the endpoints, fills this small heap (an agent is in another
   * process).
   */
  static final class Head implements java.util.concurrent.Flow.Subscriber<List<java.nio.ByteBuffer>> {
    private final java.io.ByteArrayOutputStream head = new java.io.ByteArrayOutputStream();

    @Override
    public void onSubscribe(java.util.concurrent.Flow.Subscription s) {
      s.request(Long.MAX_VALUE);
    }

    @Override
    public void onNext(List<java.nio.ByteBuffer> items) {
      for (java.nio.ByteBuffer b : items) {
        while (b.hasRemaining() && head.size() < 300) head.write(b.get());
        b.position(b.limit());
      }
    }

    @Override
    public void onError(Throwable t) {}

    @Override
    public void onComplete() {}

    String text() {
      return head.toString(StandardCharsets.UTF_8);
    }
  }

  /** The flow's reply: a message with this payload, as the reply connector gets it. */
  static Message reply(JsonNode payload) {
    return (Message)
        Proxy.newProxyInstance(
            Message.class.getClassLoader(),
            new Class<?>[] {Message.class},
            (proxy, method, a) ->
                switch (method.getName()) {
                  case "payload" -> payload;
                  case "valueAt" -> Path.parse((String) a[0]).read((Message) proxy);
                  case "error" -> null;
                  case "history", "sources" -> List.of();
                  case "tags" -> java.util.Set.of();
                  case "attachments" -> Map.of();
                  case "id", "traceId", "parentId" -> "m";
                  case "priority" -> 5;
                  default -> throw new UnsupportedOperationException(method.getName());
                });
  }

  static void fail(String why) {
    System.out.println("FAILED: " + why);
    System.exit(1);
  }
}

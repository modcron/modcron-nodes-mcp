// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.ImageContent;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
import io.modelcontextprotocol.modern.McpSchema.Tool;
import io.modelcontextprotocol.modern.McpSchema.ToolAnnotations;
import io.modelcontextprotocol.modern.server.McpRequestContext;
import io.modelcontextprotocol.modern.server.McpSyncResponse;
import io.modelcontextprotocol.modern.server.feature.McpSyncTool;
import io.modelcontextprotocol.modern.server.feature.McpSyncToolRepository;
import io.modelcontextprotocol.modern.server.feature.ToolsFeature;
import io.modelcontextprotocol.modern.server.feature.ToolsPage;
import io.modelcontextprotocol.modern.server.transport.HttpServletMcpTransport;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.HttpServletStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.servlet.Servlet;
import jakarta.servlet.ServletConfig;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;

/**
 * A stand-in remote MCP server with a fixed key, on 127.0.0.1, built on the official MCP Java SDK:
 * the stateless kind (2026-07-28) at /mcp and the kind that opens with initialize at /legacy. Three
 * tools, as a broker's server might have: get_quote (says it only reads; text and structured
 * content), get_chart (says nothing about what it does; an image) and place_order (says it changes
 * things and may destroy). A request without
 * the key is answered 401 with a {@code WWW-Authenticate} header in the shape a real server sends.
 * The stateless kind's tools can be removed and changed while it runs. Every call is counted, with
 * its arguments.
 */
final class StandInRemote implements AutoCloseable {
  static final String KEY = "stand-in-remote-key-not-a-secret";

  static final Map<String, Object> QUOTE_SCHEMA =
      Map.of(
          "type", "object",
          "properties", Map.of("symbol", Map.of("type", "string")),
          "required", List.of("symbol"),
          "additionalProperties", false);
  static final Map<String, Object> ORDER_SCHEMA =
      Map.of(
          "type", "object",
          "properties", Map.of("symbol", Map.of("type", "string"), "quantity", Map.of("type", "integer", "minimum", 1)),
          "required", List.of("symbol", "quantity"));
  static final Map<String, Object> NONE = Map.of("type", "object");

  /** A 1×1 PNG, as base64. */
  static final String PNG =
      "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNkYAAAAAYAAjCB0C8AAAAASUVORK5CYII=";

  final AtomicInteger calls = new AtomicInteger();
  final List<String> called = new CopyOnWriteArrayList<>();
  final List<Map<String, Object>> arguments = new CopyOnWriteArrayList<>();
  private final List<McpSyncTool> tools = new CopyOnWriteArrayList<>();

  /** While true, every request is refused as without the key (401): a key the server no longer takes. */
  volatile boolean refusing;

  /** While true, every request is answered 503 with Retry-After: 10 (a server down for a moment). */
  volatile boolean unavailable;

  /** The requests answered 503. */
  final AtomicInteger unavailableAnswers = new AtomicInteger();

  /** While true, every request is refused with 403 (the token is good, a right is missing). */
  volatile boolean forbidding;

  /** The requests refused with 401. */
  final AtomicInteger refused = new AtomicInteger();

  /** Lists answered. */
  final AtomicInteger lists = new AtomicInteger();

  /** When set, the next tools/list waits for it before it answers, once. */
  private final java.util.concurrent.atomic.AtomicReference<java.util.concurrent.CountDownLatch> hold =
      new java.util.concurrent.atomic.AtomicReference<>();

  /** The next tools/list of the stateless kind waits until the latch given back is counted down. */
  java.util.concurrent.CountDownLatch holdNextList() {
    java.util.concurrent.CountDownLatch l = new java.util.concurrent.CountDownLatch(1);
    hold.set(l);
    return l;
  }

  /** The WWW-Authenticate header of a 401: one of the two shapes the real servers send. */
  volatile String challenge =
      "Bearer resource_metadata=\"http://127.0.0.1/mcp/.well-known/oauth-protected-resource\"";

  private final Tomcat tomcat = new Tomcat();
  private final int port;

  StandInRemote() throws Exception {
    tools.add(quote(QUOTE_SCHEMA));
    tools.add(tool(Tool.builder("get_chart", NONE).description("A price chart.").title("Chart").build(),
        a -> CallToolResult.builder().addContent(ImageContent.builder(PNG, "image/png").build()).build()));
    tools.add(tool(Tool.builder("place_order", ORDER_SCHEMA).description("Places an order.")
        .annotations(ToolAnnotations.builder().readOnlyHint(false).destructiveHint(true).build()).build(),
        a -> a.get("symbol").equals("NONE")
            ? CallToolResult.builder().addContent(TextContent.builder("No such symbol: NONE").build()).isError(true).build()
            : CallToolResult.builder().addContent(TextContent.builder("Ordered " + a.get("quantity") + " " + a.get("symbol")).build()).build()));

    tomcat.setBaseDir(Files.createTempDirectory("stand-in-remote").toString());
    tomcat.setHostname("127.0.0.1");
    tomcat.setPort(0);
    tomcat.getConnector();
    Context ctx = tomcat.addContext("", null);

    var modern =
        io.modelcontextprotocol.modern.server.McpServer.builder()
            .serverInfo(Implementation.builder("stand-in-remote", "1.0").build())
            .feature(ToolsFeature.ofSync(new Tools()))
            .build();
    add(ctx, "modern", HttpServletMcpTransport.builder(modern).endpoint("/mcp").build(), "/mcp");

    var legacy = HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/legacy").build();
    io.modelcontextprotocol.server.McpServer.sync(legacy)
        .serverInfo("stand-in-legacy", "1.0")
        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
        .tools(SyncToolSpecification.builder()
            .tool(McpSchema.Tool.builder("get_quote", QUOTE_SCHEMA).description("A share's price.")
                .annotations(new McpSchema.ToolAnnotations("Quote", true, false, true, true, null)).build())
            .callHandler((exchange, request) -> {
              count("get_quote", request.arguments());
              return McpSchema.CallToolResult.builder().addTextContent("Quote " + request.arguments().get("symbol") + ": 101.5").build();
            })
            .build())
        .build();
    add(ctx, "legacy", legacy, "/legacy");

    tomcat.start();
    port = tomcat.getConnector().getLocalPort();
  }

  private McpSyncTool quote(Map<String, Object> schema) {
    return tool(Tool.builder("get_quote", schema).description("A share's price.").title("Quote")
        .outputSchema(Map.of("type", "object", "properties", Map.of("price", Map.of("type", "number"))))
        .annotations(ToolAnnotations.builder().readOnlyHint(true).openWorldHint(true).build()).build(),
        a -> CallToolResult.builder()
            .addContent(TextContent.builder("Quote " + a.get("symbol") + ": 101.5").build())
            .structuredContent(Map.of("symbol", a.get("symbol"), "price", 101.5))
            .build());
  }

  private void count(String name, Map<String, Object> args) {
    calls.incrementAndGet();
    called.add(name);
    arguments.add(args);
  }

  private McpSyncTool tool(Tool definition, java.util.function.Function<Map<String, Object>, CallToolResult> f) {
    return McpSyncTool.of(definition, (ctx, r) -> {
      count(definition.name(), r.arguments());
      return McpSyncResponse.<io.modelcontextprotocol.modern.McpSchema.CallToolOutcome>result(f.apply(r.arguments()));
    });
  }

  /** The server stops listing (and calling) the tool. */
  void remove(String name) {
    tools.removeIf(t -> t.definition().name().equals(name));
  }

  /** get_quote's input schema changes: it now needs an exchange too. */
  void quoteNeedsExchange() {
    remove("get_quote");
    tools.add(0, quote(Map.of(
        "type", "object",
        "properties", Map.of("symbol", Map.of("type", "string"), "exchange", Map.of("type", "string")),
        "required", List.of("symbol", "exchange"))));
  }

  private final class Tools implements McpSyncToolRepository {
    @Override
    public ToolsPage list(McpRequestContext ctx, String cursor) {
      List<Tool> now = tools.stream().map(McpSyncTool::definition).toList(); // the list as it is when asked
      java.util.concurrent.CountDownLatch l = hold.getAndSet(null);
      if (l != null) {
        try {
          l.await(30, java.util.concurrent.TimeUnit.SECONDS); // a hang bound
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      lists.incrementAndGet();
      return ToolsPage.of(now);
    }

    @Override
    public McpSyncTool find(McpRequestContext ctx, String name) {
      return tools.stream().filter(t -> t.definition().name().equals(name)).findFirst().orElse(null);
    }
  }

  /** The SDK's servlet behind a fixed-key check. */
  private void add(Context ctx, String name, Servlet inner, String path) {
    HttpServlet keyed = new HttpServlet() {
      private static final long serialVersionUID = 1L;

      @Override
      public void init(ServletConfig config) throws ServletException {
        super.init(config);
        inner.init(config);
      }

      @Override
      protected void service(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        if (forbidding) {
          resp.setStatus(403);
          resp.setContentType("application/json");
          resp.getWriter().write("{\"error\":\"insufficient_scope\"}");
          return;
        }
        if (unavailable) {
          unavailableAnswers.incrementAndGet();
          resp.setStatus(503);
          resp.setHeader("Retry-After", "10");
          return;
        }
        if (refusing || !("Bearer " + KEY).equals(req.getHeader("Authorization"))) {
          refused.incrementAndGet();
          resp.setStatus(401);
          resp.setHeader("WWW-Authenticate", challenge);
          resp.setContentType("application/json");
          resp.getWriter().write("{\"error\":\"invalid_token\",\"error_description\":\"Missing bearer token\"}");
          return;
        }
        inner.service(req, resp);
      }
    };
    Wrapper w = Tomcat.addServlet(ctx, name, keyed);
    w.setAsyncSupported(true);
    ctx.addServletMappingDecoded(path, name);
  }

  /** The MCP server service for one of its addresses, with the key (one place, for the service's fields). */
  static RemoteServer service(String url, String key) {
    return new RemoteServer(url, key, null, "auto");
  }

  RemoteServer modern() {
    return service(modernUrl(), KEY);
  }

  String modernUrl() {
    return "http://127.0.0.1:" + port + "/mcp";
  }

  String legacyUrl() {
    return "http://127.0.0.1:" + port + "/legacy";
  }

  private boolean closed;

  /** Stops the server (again: nothing). */
  @Override
  public synchronized void close() throws Exception {
    if (closed) return;
    closed = true;
    tomcat.stop();
    tomcat.destroy();
  }
}

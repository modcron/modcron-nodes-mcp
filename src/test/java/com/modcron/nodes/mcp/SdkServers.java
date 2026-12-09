// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import io.modelcontextprotocol.modern.McpSchema.CallToolResult;
import io.modelcontextprotocol.modern.McpSchema.Implementation;
import io.modelcontextprotocol.modern.McpSchema.TextContent;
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
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.catalina.Context;
import org.apache.catalina.Wrapper;
import org.apache.catalina.startup.Tomcat;

/**
 * The official MCP Java SDK's servers, in a servlet container on 127.0.0.1: the stateless kind at
 * /mcp (2026-07-28) and the kind that opens with initialize, with sessions, at /legacy. Both have
 * the same tools: echo (its text mirrored into a header), weather (structured content), fail (a
 * tool error), big (a 9,000 KiB text result) and slow (answers after 3 s). Each counts its calls.
 */
final class SdkServers implements AutoCloseable {
  static final Map<String, Object> ECHO_SCHEMA =
      Map.of(
          "type", "object",
          "properties", Map.of("text", Map.of("type", "string", "x-mcp-header", "Text")),
          "required", List.of("text"));
  static final Map<String, Object> CITY_SCHEMA =
      Map.of(
          "type", "object",
          "properties", Map.of("city", Map.of("type", "string"), "days", Map.of("type", "integer", "minimum", 1)),
          "required", List.of("city"),
          "additionalProperties", false);
  static final Map<String, Object> NONE = Map.of("type", "object");

  final AtomicInteger calls = new AtomicInteger();
  final AtomicInteger slowCalls = new AtomicInteger();
  final AtomicInteger bigCalls = new AtomicInteger();

  /** The size of the big tool's text result, in characters. */
  static final int BIG = 9000 * 1024;
  private final Tomcat tomcat = new Tomcat();
  private final int port;

  SdkServers() throws Exception {
    tomcat.setBaseDir(Files.createTempDirectory("sdk-servers").toString());
    tomcat.setHostname("127.0.0.1");
    tomcat.setPort(0);
    tomcat.getConnector();
    Context ctx = tomcat.addContext("", null);

    var modern =
        io.modelcontextprotocol.modern.server.McpServer.builder()
            .serverInfo(Implementation.builder("sdk-modern", "1.0").build())
            .feature(ToolsFeature.ofSync(new ModernTools()))
            .build();
    add(ctx, "modern", HttpServletMcpTransport.builder(modern).endpoint("/mcp").build(), "/mcp");

    var legacy = HttpServletStreamableServerTransportProvider.builder().mcpEndpoint("/legacy").build();
    io.modelcontextprotocol.server.McpServer.sync(legacy)
        .serverInfo("sdk-legacy", "1.0")
        .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
        .tools(
            legacyTool("echo", ECHO_SCHEMA, a -> text((String) a.get("text"), false)),
            legacyTool("weather", CITY_SCHEMA, a -> legacyWeather(a)),
            legacyTool("fail", NONE, a -> text("Lookup failed: no such city", true)),
            legacyTool("big", NONE, a -> {
              bigCalls.incrementAndGet();
              return text("b".repeat(BIG), false);
            }),
            legacyTool("slow", NONE, a -> {
              slowCalls.incrementAndGet();
              sleep();
              return text("late", false);
            }))
        .build();
    add(ctx, "legacy", legacy, "/legacy");

    tomcat.start();
    port = tomcat.getConnector().getLocalPort();
  }

  private static void add(Context ctx, String name, jakarta.servlet.Servlet servlet, String path) {
    Wrapper w = Tomcat.addServlet(ctx, name, servlet);
    w.setAsyncSupported(true);
    ctx.addServletMappingDecoded(path, name);
  }

  String modernUrl() {
    return "http://127.0.0.1:" + port + "/mcp";
  }

  String legacyUrl() {
    return "http://127.0.0.1:" + port + "/legacy";
  }

  private static void sleep() {
    try {
      Thread.sleep(3000);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  // ---------------------------------------------------------------- the stateless kind

  private final class ModernTools implements McpSyncToolRepository {
    private final List<McpSyncTool> tools =
        List.of(
            tool("echo", ECHO_SCHEMA, (ctx, r) -> modern((String) r.arguments().get("text"), false, null)),
            tool("weather", CITY_SCHEMA, (ctx, r) -> modern(
                "Sunny in " + r.arguments().get("city"), false,
                Map.of("city", r.arguments().get("city"), "temp", 21))),
            tool("fail", NONE, (ctx, r) -> modern("Lookup failed: no such city", true, null)),
            tool("big", NONE, (ctx, r) -> {
              bigCalls.incrementAndGet();
              return modern("b".repeat(BIG), false, null);
            }),
            tool("slow", NONE, (ctx, r) -> {
              slowCalls.incrementAndGet();
              sleep();
              return modern("late", false, null);
            }));

    private McpSyncTool tool(String name, Map<String, Object> schema, McpSyncTool.Handler handler) {
      return McpSyncTool.of(
          io.modelcontextprotocol.modern.McpSchema.Tool.builder(name, schema).description("Does " + name + ".").build(),
          (ctx, r) -> {
            calls.incrementAndGet();
            return handler.call(ctx, r);
          });
    }

    @Override
    public ToolsPage list(McpRequestContext ctx, String cursor) {
      return ToolsPage.of(tools.stream().map(McpSyncTool::definition).toList());
    }

    @Override
    public McpSyncTool find(McpRequestContext ctx, String name) {
      return tools.stream().filter(t -> t.definition().name().equals(name)).findFirst().orElse(null);
    }
  }

  private static McpSyncResponse<io.modelcontextprotocol.modern.McpSchema.CallToolOutcome> modern(String text, boolean error, Object structured) {
    var b = CallToolResult.builder().addContent(TextContent.builder(text).build()).isError(error);
    if (structured != null) b.structuredContent(structured);
    return McpSyncResponse.<io.modelcontextprotocol.modern.McpSchema.CallToolOutcome>result(b.build());
  }

  // ---------------------------------------------------------------- the initialize kind

  private SyncToolSpecification legacyTool(
      String name, Map<String, Object> schema, java.util.function.Function<Map<String, Object>, McpSchema.CallToolResult> f) {
    return SyncToolSpecification.builder()
        .tool(McpSchema.Tool.builder(name, schema).description("Does " + name + ".").build())
        .callHandler(
            (exchange, request) -> {
              calls.incrementAndGet();
              return f.apply(request.arguments());
            })
        .build();
  }

  private static McpSchema.CallToolResult text(String text, boolean error) {
    return McpSchema.CallToolResult.builder().addTextContent(text).isError(error).build();
  }

  private static McpSchema.CallToolResult legacyWeather(Map<String, Object> a) {
    return McpSchema.CallToolResult.builder()
        .addTextContent("Sunny in " + a.get("city"))
        .structuredContent(Map.of("city", a.get("city"), "temp", 21))
        .build();
  }

  @Override
  public void close() throws Exception {
    tomcat.stop();
    tomcat.destroy();
  }
}

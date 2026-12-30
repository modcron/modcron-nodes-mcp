// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What the plugin registers: MCP Call and the MCP server service, and, with the server's endpoint
 * API (Node API 0.8), MCP Tool, MCP Error and the MCP endpoint service.
 */
class ShippedTypesTest {

  @Test
  void thePluginRegistersItsSixTypes() throws Exception {
    List<String> registered;
    // the index the Node API's annotation processor writes into the plugin's own classes
    java.nio.file.Path classes =
        java.nio.file.Path.of(McpCall.class.getProtectionDomain().getCodeSource().getLocation().toURI());
    try (InputStream in = java.nio.file.Files.newInputStream(classes.resolve("META-INF/modcron/node-types"))) {
      registered =
          Arrays.stream(new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\R"))
              .map(String::strip)
              .filter(l -> !l.isEmpty() && !l.endsWith("package-info"))
              .sorted()
              .toList();
    }
    assertThat(registered)
        .containsExactly(
            "com.modcron.nodes.mcp.McpBridge",
            "com.modcron.nodes.mcp.McpCall",
            "com.modcron.nodes.mcp.McpEndpoint",
            "com.modcron.nodes.mcp.McpError",
            "com.modcron.nodes.mcp.McpTool",
            "com.modcron.nodes.mcp.RemoteServer");
  }
}

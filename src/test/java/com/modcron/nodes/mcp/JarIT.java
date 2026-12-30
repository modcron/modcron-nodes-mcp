// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.charset.StandardCharsets;
import java.util.jar.JarFile;
import org.junit.jupiter.api.Test;

/** The built plugin jar: licence texts travel with it, and the bundled kit is relocated. */
class JarIT {

  @Test
  void licencesNoticeAndRelocatedKitAreInTheJar() throws Exception {
    try (JarFile jar = new JarFile(System.getProperty("jar"))) {
      assertThat(jar.getEntry("META-INF/LICENSE")).as("the plugin's licence").isNotNull();
      assertThat(jar.getEntry("META-INF/LICENSES/modcron-plugin-kit-LICENSE")).as("the kit's licence").isNotNull();
      String kitLicence =
          new String(jar.getInputStream(jar.getEntry("META-INF/LICENSES/modcron-plugin-kit-LICENSE")).readAllBytes(),
              StandardCharsets.UTF_8);
      assertThat(kitLicence).contains("Apache License", "Version 2.0");
      String notice =
          new String(jar.getInputStream(jar.getEntry("META-INF/NOTICE")).readAllBytes(), StandardCharsets.UTF_8);
      assertThat(notice).contains("Modcron plugin kit", "Apache License 2.0", "META-INF/LICENSES/modcron-plugin-kit-LICENSE");
      assertThat(jar.stream().map(e -> e.getName()))
          .anyMatch(n -> n.startsWith("com/modcron/nodes/mcp/kit/"))
          .noneMatch(n -> n.startsWith("com/modcron/kit/"));
      String types =
          new String(jar.getInputStream(jar.getEntry("META-INF/modcron/node-types")).readAllBytes(), StandardCharsets.UTF_8);
      assertThat(types.lines().map(String::strip).filter(l -> !l.isEmpty() && !l.endsWith("package-info")).sorted())
          .as("the jar registers the plugin's six types")
          .containsExactly(
              "com.modcron.nodes.mcp.McpBridge",
              "com.modcron.nodes.mcp.McpCall",
              "com.modcron.nodes.mcp.McpEndpoint",
              "com.modcron.nodes.mcp.McpError",
              "com.modcron.nodes.mcp.McpTool",
              "com.modcron.nodes.mcp.RemoteServer");
      assertThat(jar.getManifest().getMainAttributes().getValue("Modcron-Plugin-Id")).isEqualTo("modcron-nodes-mcp");
      assertThat(jar.getManifest().getMainAttributes().getValue("Modcron-Node-API-Version")).isNull();
    }
  }
}

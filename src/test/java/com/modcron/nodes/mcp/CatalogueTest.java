// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.engine.Engine;
import com.modcron.engine.FieldInfo;
import com.modcron.engine.NodeTypeInfo;
import com.modcron.engine.ServiceTypeInfo;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/** What the configuration window and bots see of this plugin's types. */
class CatalogueTest {
  static Engine engine;

  @BeforeAll
  static void load() {
    engine =
        Engine.builder()
            .classPathNodeTypes(false)
            .nodeTypes(Registered.Tool.class, Registered.Error.class, RegisteredEndpoint.class, McpCall.class, RemoteServer.class)
            .build();
    engine.start();
  }

  @AfterAll
  static void close() {
    engine.shutdown(Duration.ZERO);
  }

  static void everyFieldHasLabelAndHelp(String owner, List<FieldInfo> fields) {
    for (FieldInfo f : fields) {
      assertThat(f.label()).as(owner + "." + f.name()).isNotBlank();
      assertThat(f.help()).as(owner + "." + f.name()).isNotBlank();
      if (f.templates()) {
        assertThat(f.help()).as(owner + "." + f.name() + " says {{path}}").contains("{{path}}");
      }
      if (f.fields() != null) {
        everyFieldHasLabelAndHelp(owner + "." + f.name(), f.fields());
      }
    }
  }

  @Test
  void theNodeTypes() {
    List<NodeTypeInfo> types = engine.monitor().nodeTypes();
    assertThat(types).extracting(NodeTypeInfo::id).containsExactlyInAnyOrder("mcp-tool", "mcp-error", "mcp-call");
    NodeTypeInfo tool = types.stream().filter(t -> t.id().equals("mcp-tool")).findFirst().orElseThrow();
    assertThat(tool.replyConnector()).isTrue();
    assertThat(tool.triggerable()).isTrue();
    assertThat(tool.category()).isEqualTo("triggers");
    var endpoint = tool.fields().stream().filter(f -> f.name().equals("endpoint")).findFirst().orElseThrow();
    assertThat(endpoint.kind()).isEqualTo("service");
    assertThat(endpoint.serviceType()).isEqualTo("mcp-endpoint");
    NodeTypeInfo error = types.stream().filter(t -> t.id().equals("mcp-error")).findFirst().orElseThrow();
    assertThat(error.simulateSafe()).isTrue();
    for (NodeTypeInfo t : types) {
      assertThat(t.description()).as(t.id()).isNotBlank();
      everyFieldHasLabelAndHelp(t.id(), t.fields());
    }
  }

  @Test
  void theRemoteServerServiceAndMcpCall() {
    ServiceTypeInfo s =
        engine.monitor().serviceTypes().stream()
            .filter(t -> t.id().equals("mcp-server"))
            .findFirst()
            .orElseThrow();
    everyFieldHasLabelAndHelp("mcp-server", s.fields());
    assertThat(s.fields().stream().filter(f -> f.name().equals("key")).findFirst().orElseThrow().kind())
        .isEqualTo("secret");
    NodeTypeInfo call =
        engine.monitor().nodeTypes().stream().filter(t -> t.id().equals("mcp-call")).findFirst().orElseThrow();
    assertThat(call.simulateSafe()).isFalse();
    var server = call.fields().stream().filter(f -> f.name().equals("server")).findFirst().orElseThrow();
    assertThat(server.serviceType()).isEqualTo("mcp-server");
    assertThat(call.fields().stream().filter(f -> f.name().equals("tool")).findFirst().orElseThrow().optionsFrom())
        .isEqualTo("tools");
  }

  @Test
  void theEndpointService() {
    ServiceTypeInfo s =
        engine.monitor().serviceTypes().stream()
            .filter(t -> t.id().equals("mcp-endpoint"))
            .findFirst()
            .orElseThrow();
    assertThat(s.description()).isNotBlank();
    // its settings are McpEndpoint's (the descriptor moves back there with Node API 0.8)
    for (var c : McpEndpoint.class.getRecordComponents()) {
      com.modcron.node.Field f = c.getAnnotation(com.modcron.node.Field.class);
      assertThat(f).as(c.getName()).isNotNull();
      assertThat(f.label()).as(c.getName()).isNotBlank();
      assertThat(f.help()).as(c.getName()).isNotBlank();
    }
    assertThat(McpEndpoint.class.getRecordComponents()[4].getAnnotation(com.modcron.node.Field.class).kind())
        .isEqualTo(com.modcron.node.FieldKind.SECRET);
  }

}

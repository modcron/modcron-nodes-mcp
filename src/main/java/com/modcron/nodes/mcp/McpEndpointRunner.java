// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HeldCaller;
import com.modcron.node.HttpRequest;
import com.modcron.node.Logger;
import com.modcron.node.Member;
import com.modcron.node.Members;
import com.modcron.node.NodeError;
import com.modcron.node.NodeMemory;
import com.modcron.node.PendingReply;
import com.modcron.node.ServiceEndpoint;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;

/**
 * The MCP endpoint as the server runs it: one per MCP endpoint service, owning its path. It adapts
 * the server's endpoint host to the plugin's own {@link EndpointHost}, which the protocol code
 * ({@link McpServer}) is written against: the members of type MCP Tool become the tools, read from
 * the server's snapshot and rebuilt only when its generation moves; the members of type MCP Bridge
 * offer the remote tools their nodes read last ({@link BridgeTools}), looked up at each request.
 */
public class McpEndpointRunner implements ServiceEndpoint<McpEndpoint> {
  private volatile McpServer server;

  @Override
  public void start(com.modcron.node.EndpointHost<McpEndpoint> host) {
    server = new McpServer(new Adapter(host));
  }

  @Override
  public void handle(HttpRequest request, PendingReply reply) {
    McpServer s = server;
    if (s == null) {
      reply.send(McpServer.shortOfMemory()); // not started: the engine answers before start ends
      return;
    }
    s.handle(request, reply);
  }

  @Override
  public void stop() {
    server = null;
  }

  /** The server's endpoint host as the plugin's seam. */
  static final class Adapter implements EndpointHost {
    private final com.modcron.node.EndpointHost<McpEndpoint> host;

    /**
     * The MCP Tool members and the bridge members as of a snapshot's generation: read again only
     * when it moves.
     */
    private record Tools(long generation, List<ToolMember> tools, List<Member> bridges) {}

    private volatile Tools tools = new Tools(Long.MIN_VALUE, List.of(), List.of());

    Adapter(com.modcron.node.EndpointHost<McpEndpoint> host) {
      this.host = host;
    }

    @Override
    public McpEndpoint settings() {
      return host.settings();
    }

    @Override
    public List<ToolMember> members() {
      return snapshot().tools();
    }

    @Override
    public List<OfferedTool> bridged() {
      List<OfferedTool> list = new ArrayList<>();
      for (Member member : snapshot().bridges()) {
        // the members are the snapshot's; the lists are read afresh, as a bridge changes its own
        BridgeTools.Listing listing = BridgeTools.get(member.namespaceId(), member.nodeId());
        list.addAll(BridgedTool.of(member, member.shown(), listing));
      }
      return list;
    }

    private Tools snapshot() {
      Members m = host.members();
      Tools t = tools;
      if (t.generation() == m.generation()) return t;
      List<ToolMember> list = new ArrayList<>();
      List<Member> bridges = new ArrayList<>();
      for (Member member : m.all()) {
        if ("mcp-bridge".equals(member.type())) {
          bridges.add(member);
          continue;
        }
        if (!"mcp-tool".equals(member.type())) continue;
        McpTool.Config config;
        try {
          config = Protocol.JSON.treeToValue(member.shown(), McpTool.Config.class);
        } catch (RuntimeException e) {
          host.log().warn("The MCP Tool '" + member.name() + "' is left out: its settings could not be read.");
          continue;
        }
        list.add(new Tool(member, config));
      }
      Tools fresh = new Tools(m.generation(), List.copyOf(list), List.copyOf(bridges));
      tools = fresh;
      return fresh;
    }

    @Override
    public Logger log() {
      return host.log();
    }

    @Override
    public NodeMemory memory() {
      return host.memory();
    }
  }

  /** One MCP Tool member. */
  private record Tool(Member member, McpTool.Config config) implements EndpointHost.ToolMember {
    @Override
    public String nodeId() {
      return member.nodeId();
    }

    @Override
    public String nodeName() {
      return member.name();
    }

    @Override
    public boolean enabled() {
      return member.enabled();
    }

    @Override
    public void call(JsonNode arguments, Duration deadline, HeldCaller caller) throws NodeError {
      member.serve(arguments, deadline, caller);
    }
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;
import java.util.List;

/**
 * An MCP endpoint: the address on the flows port that AI agents connect to, what they see of it,
 * and the key they must present. Its tools are the MCP Tool nodes that name it, deployed and
 * enabled.
 */
@ServiceType(
    id = "mcp-endpoint",
    name = "MCP endpoint",
    description =
        "An address on the flows port where AI agents (MCP clients) find and call tools. Each MCP"
            + " Tool node that names this endpoint is one tool, while it is deployed and enabled."
            + " Agents must send the key as 'Authorization: Bearer <key>'. Speaks the Model Context"
            + " Protocol over streamable HTTP, both the stateless revision (2026-07-28) and the"
            + " earlier ones that open with 'initialize'.",
    icon = "plug-connected",
    endpoint = McpEndpointRunner.class)
public record McpEndpoint(
    @Field(
            label = "Path",
            required = true,
            help =
                "The endpoint's path, such as /mcp/home. On the standard listener the address"
                    + " agents use is http://<host>:8081/hooks/<namespace id>/mcp/home; on any other"
                    + " listener it is http://<host>:<its port>/mcp/home.")
        String path,
    @Field(
            label = "Listener",
            kind = FieldKind.LISTENER,
            pathField = "path",
            help = "Which HTTP listener for flows serves the endpoint. Empty: the standard one.")
        String listener,
    @Field(
            label = "Name",
            required = true,
            help =
                "The name agents show for this endpoint, such as 'Home automation'. Agents see it"
                    + " next to the tools.")
        String name,
    @Field(
            label = "Description",
            kind = FieldKind.MULTILINE,
            help =
                "What the endpoint is for and how to use its tools, for the AI model: sent to"
                    + " agents as the server's instructions.")
        String description,
    @Field(
            label = "Key",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "The key agents must present, as 'Authorization: Bearer <key>'. A request without"
                    + " it, or with another, is refused (401). Use a long random key; spaces and"
                    + " line breaks around it are ignored. Kept in the"
                    + " server's encrypted secrets file; never shown again, never written to a log, an error or a"
                    + " message.")
        String key,
    @Field(
            label = "Allowed origins",
            kind = FieldKind.LIST,
            help =
                "Web pages allowed to call the endpoint from a browser, such as"
                    + " https://app.example.com. A request that carries an Origin header not in"
                    + " this list is refused (403), which stops a web page from reaching the"
                    + " endpoint through someone's browser. Agents that are not browsers send no"
                    + " Origin and are not affected. Empty: no browser page may call it.")
        List<String> allowedOrigins,
    @Field(
            label = "Calls per minute",
            kind = FieldKind.NUMBER,
            defaultValue = "60",
            help =
                "How many tool calls the endpoint takes in a minute, all tools and agents"
                    + " together. A call over the limit is not run: the agent is told to try again"
                    + " in a few seconds.")
        Integer callsPerMinute) {

  /** The calls a minute when none is set. */
  static final int DEFAULT_CALLS_PER_MINUTE = 60;

  int callsPerMinuteOrDefault() {
    return callsPerMinute == null ? DEFAULT_CALLS_PER_MINUTE : callsPerMinute;
  }

  List<String> allowedOriginsOrNone() {
    return allowedOrigins == null ? List.of() : allowedOrigins;
  }

  /** Without the key: for anything printed. */
  @Override
  public String toString() {
    return "McpEndpoint[path=" + path + ", listener=" + listener + ", name=" + name + "]";
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;
import java.util.List;

/**
 * The MCP endpoint's service descriptor as it becomes with Node API 0.8, for the catalogue test
 * until then (the plugin jar does not register it yet). It moves back onto {@link McpEndpoint}.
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
    icon = "plug-connected")
public record RegisteredEndpoint(
    @Field(label = "Path", required = true, help = "See McpEndpoint.") String path,
    @Field(label = "Key", kind = FieldKind.SECRET, required = true, help = "See McpEndpoint.") String key,
    @Field(label = "Allowed origins", kind = FieldKind.LIST, help = "See McpEndpoint.") List<String> allowedOrigins) {}

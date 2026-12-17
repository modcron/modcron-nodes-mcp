// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/** Another MCP server whose tools a flow calls with MCP Call: its address and its key. */
@ServiceType(
    id = "mcp-server",
    name = "MCP server",
    description =
        "An MCP server elsewhere (any program that offers tools over the Model Context Protocol,"
            + " streamable HTTP) whose tools MCP Call nodes call. It speaks the stateless revision"
            + " (2026-07-28) and, by default, falls back to the earlier revisions that open with"
            + " 'initialize'. It speaks HTTP only, not stdio: a server that starts as a program"
            + " on the command line (most examples) must be started in its HTTP mode, or have an"
            + " HTTP gateway in front of it.",
    icon = "plug")
public record RemoteServer(
    @Field(
            label = "Address",
            required = true,
            help =
                "The server's MCP endpoint, such as https://tools.example.com/mcp. http or https;"
                    + " no user name or password in it (use the key).")
        String url,
    @Field(
            label = "Key",
            kind = FieldKind.SECRET,
            help =
                "The key or token the server wants, if any. Sent as 'Authorization: Bearer <key>',"
                    + " or in the header named below. Kept in the server's encrypted secrets file; never shown again,"
                    + " never written to a log, an error or a message.")
        String key,
    @Field(
            label = "Key header",
            defaultValue = "\"Authorization\"",
            help =
                "The header the key goes in. Authorization (the usual): 'Bearer <key>'. Any other"
                    + " name, such as X-API-Key: the key as it is.")
        String keyHeader,
    @Field(
            label = "Protocol",
            kind = FieldKind.SELECT,
            options = {"auto", "2026-07-28", "initialize"},
            defaultValue = "\"auto\"",
            help =
                "auto: ask the server which revision it speaks (server/discover) and use the"
                    + " stateless one if it can, else the earlier revisions that open with"
                    + " 'initialize'. 2026-07-28: the stateless revision only. initialize: the"
                    + " earlier revisions only (2025-11-25 back to 2025-03-26).")
        String protocol) {

  String keyHeaderOrDefault() {
    return keyHeader == null || keyHeader.isBlank() ? "Authorization" : keyHeader.strip();
  }

  String protocolOrDefault() {
    return protocol == null || protocol.isBlank() ? "auto" : protocol.strip();
  }

  /** Without the key: for anything printed. */
  @Override
  public String toString() {
    return "RemoteServer[url=" + url + ", keyHeader=" + keyHeaderOrDefault() + ", protocol=" + protocolOrDefault() + "]";
  }
}

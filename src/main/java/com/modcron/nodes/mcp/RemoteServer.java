// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.OAuth;
import com.modcron.node.ServiceType;
import java.util.List;

/**
 * Another MCP server whose tools a flow calls with MCP Call: its address, and how Modcron proves
 * who it is there: a fixed key, or a sign-in the server keeps and renews (OAuth, found from the
 * address when the owner presses Sign in).
 */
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
@OAuth(
    discoverFromField = "url",
    signInField = "authentication",
    signInValue = RemoteServer.AUTHENTICATION_SIGN_IN,
    scopesField = "scopes",
    clientIdField = "clientId",
    clientSecretField = "clientSecret")
public record RemoteServer(
    @Field(
            label = "Address",
            required = true,
            help =
                "The server's MCP endpoint, such as https://tools.example.com/mcp. http or https;"
                    + " no user name or password in it (use the key).")
        String url,
    @Field(
            label = "How to sign in",
            kind = FieldKind.SELECT,
            options = {AUTHENTICATION_KEY, AUTHENTICATION_SIGN_IN},
            optionLabels = {"A fixed key", "Sign in"},
            defaultValue = "\"" + AUTHENTICATION_KEY + "\"",
            help =
                "A fixed key: send the key below, or nothing if it is empty. Sign in: once the service"
                    + " is deployed, press Sign in in Settings › Services (OAuth). The MCP server's sign-in"
                    + " is found from its address, you tick the scopes, and Modcron keeps the sign-in"
                    + " and renews it by itself.")
        String authentication,
    @Field(
            label = "Key",
            kind = FieldKind.SECRET,
            showWhen = "authentication!=" + AUTHENTICATION_SIGN_IN,
            help =
                "The key or token the server wants, if any. Sent as 'Authorization: Bearer <key>',"
                    + " or in the header named below. Kept in the server's encrypted secrets file; not shown again,"
                    + " not written to a log, an error or a message.")
        String key,
    @Field(
            label = "Key header",
            defaultValue = "\"Authorization\"",
            showWhen = "authentication!=" + AUTHENTICATION_SIGN_IN,
            help =
                "The header the key goes in. Authorization (the usual): 'Bearer <key>'. Any other"
                    + " name, such as X-API-Key: the key as it is.")
        String keyHeader,
    @Field(
            label = "Client id",
            showWhen = "authentication=" + AUTHENTICATION_SIGN_IN,
            help =
                "Leave it empty: at Sign in, Modcron registers itself at the provider, which most"
                    + " MCP servers allow. Fill it in only when the provider gave you a client id for"
                    + " an app of your own.")
        String clientId,
    @Field(
            label = "Client secret",
            kind = FieldKind.SECRET,
            showWhen = "authentication=" + AUTHENTICATION_SIGN_IN,
            help =
                "Only for a client id that came with a secret. Kept in the server's encrypted"
                    + " secrets file; not shown again, not written to a log, an error or a"
                    + " message.")
        String clientSecret,
    @Field(
            label = "Scopes",
            kind = FieldKind.LIST,
            showWhen = "authentication=" + AUTHENTICATION_SIGN_IN,
            help =
                "What you allow Modcron to do at the provider. Leave it empty and choose when you"
                    + " sign in: the Sign in window lists the scopes the server offers, and only what"
                    + " you tick is asked for. If the MCP server lists no scopes, the ones typed here"
                    + " are offered; with none here either, the provider decides, and the Sign in"
                    + " window says so first. Changing them needs a new sign-in.")
        List<String> scopes,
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

  /** The authentication that sends the key: also what a service saved without one has. */
  static final String AUTHENTICATION_KEY = "key";

  /** The authentication that sends the access token of the service's sign-in. */
  static final String AUTHENTICATION_SIGN_IN = "sign-in";

  /** A service that sends a key (or nothing), as every service was before sign-in. */
  public RemoteServer(String url, String key, String keyHeader, String protocol) {
    this(url, null, key, keyHeader, null, null, null, protocol);
  }

  /** Whether the service signs in: then its access token is sent, never its key. */
  boolean signsIn() {
    return authentication != null && authentication.strip().equals(AUTHENTICATION_SIGN_IN);
  }

  String keyHeaderOrDefault() {
    return keyHeader == null || keyHeader.isBlank() ? "Authorization" : keyHeader.strip();
  }

  String protocolOrDefault() {
    return protocol == null || protocol.isBlank() ? "auto" : protocol.strip();
  }

  /** Without the key or the client secret: for anything printed. */
  @Override
  public String toString() {
    return "RemoteServer[url=" + url + ", authentication=" + (signsIn() ? AUTHENTICATION_SIGN_IN : AUTHENTICATION_KEY)
        + ", keyHeader=" + keyHeaderOrDefault() + ", protocol=" + protocolOrDefault() + "]";
  }
}

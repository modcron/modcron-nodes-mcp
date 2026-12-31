// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.kit.CallFailed;
import com.modcron.kit.KitAnswer;
import com.modcron.kit.KitHttp;
import com.modcron.kit.KitRequest;
import com.modcron.kit.Sleeper;
import com.modcron.node.FormView;
import com.modcron.node.MemoryLease;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.lang.reflect.Method;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Talks to another MCP server over streamable HTTP: finds out which revision it speaks, lists its
 * tools and calls one. A tools/call is sent once and never again, whatever happens to it: the
 * revision is settled first with requests that change nothing (server/discover, initialize).
 *
 * <p>The stateless revision (2026-07-28) carries its version in every request; the earlier ones
 * open a session with initialize, which is closed again after each use.
 */
final class McpClient implements AutoCloseable {
  /** What the client calls itself. */
  static final String CLIENT_NAME = "Modcron";

  /** Wait for a request that is not a tool call. */
  static final Duration SHORT_WAIT = Duration.ofSeconds(15);

  /** Requests that change nothing on the server. */
  static final Set<String> READ_ONLY = Set.of("server/discover", "initialize", "tools/list");

  /**
   * The most bytes of an answer read, streamed answers included: MCP Call's help and the README
   * promise it. Set on every client, as the plugin kit no longer stops answers by default.
   */
  static final long ANSWER_CAP = 10L * 1024 * 1024;

  /** The most pages of tools read. */
  static final int MAX_PAGES = 20;

  /** Which revision a server speaks. */
  enum Era {
    MODERN,
    LEGACY
  }

  /**
   * One tool as the server lists it.
   *
   * @param definition the tool's whole entry in the server's list, as sent (title, annotations,
   *     output schema and anything else the server gives): an MCP Bridge offers it on
   */
  record Tool(String name, String description, JsonNode inputSchema, JsonNode definition) {
    /** A tool known by its name, description and input schema only (its whole entry: none). */
    Tool(String name, String description, JsonNode inputSchema) {
      this(name, description, inputSchema, null);
    }
  }

  /** The tools a server lists, and how long the list may be kept (milliseconds). */
  record Tools(List<Tool> tools, long keepMillis) {
    Tool find(String name) {
      for (Tool t : tools) if (t.name().equals(name)) return t;
      return null;
    }

    List<String> names() {
      List<String> n = new ArrayList<>();
      for (Tool t : tools) n.add(t.name());
      n.sort(null);
      return n;
    }
  }

  /** The server lists no tool of that name. */
  static final class NoSuchTool extends NodeError {
    private static final long serialVersionUID = 1L;

    NoSuchTool(String message) {
      super(message);
    }
  }

  /** The server refused the key or the sign-in (401, 403): nothing was done. */
  static final class KeyRefused extends NodeError {
    private static final long serialVersionUID = 1L;

    KeyRefused(String message) {
      super(message);
    }
  }

  /** The server asks for input (a question for the user or a model) before it answers. */
  static final class NeedsInput extends NodeError {
    private static final long serialVersionUID = 1L;

    NeedsInput(String message) {
      super(message);
    }
  }

  /** A JSON-RPC error the server answered with. */
  static final class ServerError extends NodeError {
    private static final long serialVersionUID = 1L;
    final int code;

    ServerError(int code, String message) {
      super(message);
      this.code = code;
    }
  }

  private final KitHttp http;
  private final KitHttp goodbye;
  private final String path;
  private final RemoteServer server;
  private final NodeMemory memory;
  private final ServiceSignIn signIn;
  private final AtomicLong ids = new AtomicLong();

  /** A client that sends the service's key (or nothing). */
  McpClient(KitHttp http, KitHttp goodbye, RemoteServer server, NodeMemory memory) {
    this(http, goodbye, server, memory, null);
  }

  /**
   * @param http a client for the server's origin, with the key given as a secret, or signing each
   *     call with the service's access token
   * @param goodbye the same, but one that makes a single try: it ends a session. By then the tool has
   *     run, and a stop that fell in a wait for another try would put the message back into the inbox
   *     and have the tool called a second time.
   * @param signIn the tokens both clients sign with, for a service that signs in; else null
   */
  McpClient(KitHttp http, KitHttp goodbye, RemoteServer server, NodeMemory memory, ServiceSignIn signIn) {
    this.http = http;
    this.goodbye = goodbye;
    this.server = server;
    this.memory = memory;
    this.signIn = signIn;
    URI u = URI.create(server.url().strip());
    String p = u.getRawPath() == null || u.getRawPath().isEmpty() ? "/" : u.getRawPath();
    this.path = u.getRawQuery() == null ? p : p + "?" + u.getRawQuery();
  }

  /** A client for a running node: the service's key, or its sign-in's access token. */
  static McpClient forNode(NodeHost<?> host, String serviceName, RemoteServer server) throws NodeError {
    return of(builder(host, serviceName, server), server, host.memory(), signIn(host, serviceName, server));
  }

  /**
   * A client for a node that waits between tries in its own way, such as a trigger, which the kit
   * gives no host wait.
   */
  static McpClient forNode(NodeHost<?> host, String serviceName, RemoteServer server, Sleeper waits)
      throws NodeError {
    return of(
        builder(host, serviceName, server).waits(waits), server, host.memory(), signIn(host, serviceName, server));
  }

  private static KitHttp.Builder builder(NodeHost<?> host, String serviceName, RemoteServer server)
      throws NodeError {
    return KitHttp.of(host, origin(server))
        .service("the MCP server '" + serviceName.strip() + "'")
        .timeout(SHORT_WAIT)
        .answerCap(ANSWER_CAP);
  }

  private static ServiceSignIn signIn(NodeHost<?> host, String serviceName, RemoteServer server) {
    return server.signsIn() ? ServiceSignIn.of(host, serviceName.strip(), server.url().strip()) : null;
  }

  /**
   * A client from a builder for the server's origin, which this gives the key or the tokens to sign
   * with; the goodbye client makes one try.
   */
  static McpClient of(KitHttp.Builder b, RemoteServer server, NodeMemory memory, ServiceSignIn signIn) {
    credentials(b, server, signIn);
    return new McpClient(b.build(), b.maxTries(1).build(), server, memory, signIn);
  }

  /**
   * A client for a configuration form's live list: one try, a short wait, nothing counted in
   * working memory.
   */
  static McpClient forForm(FormView form, String serviceName, RemoteServer server) throws NodeError {
    KitHttp.Builder b =
        KitHttp.builder(form.httpClient(), origin(server))
            .service("the MCP server '" + serviceName.strip() + "'")
            .timeout(Duration.ofSeconds(4))
            .answerCap(ANSWER_CAP)
            .maxTries(1)
            .waits(Thread::sleep);
    ServiceSignIn signIn = server.signsIn() ? ServiceSignIn.of(form, serviceName.strip(), server.url().strip()) : null;
    credentials(b, server, signIn);
    KitHttp http = b.build(); // it makes one try as it is
    return new McpClient(http, http, server, NodeMemory.UNCOUNTED, signIn);
  }

  /** A service that signs in sends only its token (as Bearer, as MCP asks), never its key. */
  private static void credentials(KitHttp.Builder b, RemoteServer server, ServiceSignIn signIn) {
    if (signIn != null) {
      b.bearer(signIn);
    } else if (server.key() != null && !server.key().isBlank()) {
      b.secret(server.key().strip());
    }
  }

  /** The origin of a server's address (scheme, host, port), the base its client is made for. */
  static String origin(RemoteServer server) throws NodeError {
    String url = server.url() == null ? "" : server.url().strip();
    URI u;
    try {
      u = URI.create(url);
    } catch (IllegalArgumentException e) {
      throw new NodeError("The MCP server's address is not an address: " + url);
    }
    if (u.getScheme() == null
        || !(u.getScheme().equalsIgnoreCase("http") || u.getScheme().equalsIgnoreCase("https"))
        || u.getHost() == null) {
      throw new NodeError("The MCP server's address must start with http:// or https://, such as https://tools.example.com/mcp.");
    }
    if (u.getRawUserInfo() != null) {
      throw new NodeError("The MCP server's address has a user name in it: put the key in the Key field instead.");
    }
    return u.getScheme() + "://" + u.getRawAuthority();
  }

  /** The key's header and value, or none (a service that signs in: its client adds the token). */
  Map<String, String> keyHeader() {
    if (signIn != null) return Map.of();
    String key = server.key() == null ? "" : server.key().strip();
    if (key.isEmpty()) return Map.of();
    String header = server.keyHeaderOrDefault();
    return Map.of(header, header.equalsIgnoreCase("Authorization") ? "Bearer " + key : key);
  }

  /** Settles which revision the server speaks, with requests that change nothing. */
  Era era() throws NodeError {
    switch (server.protocolOrDefault()) {
      case "2026-07-28" -> {
        return Era.MODERN;
      }
      case "initialize" -> {
        return Era.LEGACY;
      }
      default -> {}
    }
    Reply r = post(modernRequest("server/discover", Protocol.NODES.objectNode()), modernHeaders("server/discover", null), SHORT_WAIT);
    JsonNode m = r.message;
    if (m != null && m.has("result")) {
      for (JsonNode v : m.path("result").path("supportedVersions")) {
        if (Protocol.isModern(v.asString(""))) return Era.MODERN;
      }
      return Era.LEGACY;
    }
    int code = m == null ? 0 : m.path("error").path("code").asInt(0);
    if (code == Protocol.UNSUPPORTED_VERSION) {
      for (JsonNode v : m.path("error").path("data").path("supported")) {
        if (Protocol.isModern(v.asString(""))) return Era.MODERN;
      }
      for (JsonNode v : m.path("error").path("data").path("supported")) {
        if (Protocol.isLegacy(v.asString(""))) return Era.LEGACY;
      }
      throw new NodeError(
          "The MCP server speaks none of the revisions this node knows; it offers "
              + m.path("error").path("data").path("supported") + ".");
    }
    if (code == Protocol.HEADER_MISMATCH || code == -32021 || (r.status == 404 && code == Protocol.METHOD_NOT_FOUND)) {
      return Era.MODERN; // a modern error: a server of the stateless revision
    }
    return Era.LEGACY; // anything else: a server that opens with initialize
  }

  /** The tools the server lists, all pages. */
  Tools tools(Era era) throws NodeError {
    List<Tool> tools = new ArrayList<>();
    long keep = 30_000;
    try (Session s = open(era)) {
      String cursor = null;
      for (int page = 0; page < MAX_PAGES; page++) {
        ObjectNode params = Protocol.NODES.objectNode();
        if (cursor != null) params.put("cursor", cursor);
        JsonNode result = s.request("tools/list", params, null, Map.of(), SHORT_WAIT);
        for (JsonNode t : result.path("tools")) {
          if (t.path("name").isString()) {
            tools.add(new Tool(t.get("name").stringValue(), t.path("description").asString(""), t.path("inputSchema"), t));
          }
        }
        if (era == Era.MODERN && result.path("ttlMs").isNumber()) {
          keep = Math.clamp(result.get("ttlMs").asLong(), 0, 300_000);
        }
        JsonNode next = result.get("nextCursor");
        if (next == null || !next.isString() || next.stringValue().isEmpty()) break;
        cursor = next.stringValue();
      }
    }
    return new Tools(List.copyOf(tools), keep);
  }

  /** Calls a tool, once: its result as the server sent it. */
  JsonNode call(Era era, Tool tool, JsonNode arguments, Duration wait) throws NodeError {
    Map<String, String> mirrored = mirroredHeaders(tool, arguments);
    ObjectNode params = Protocol.NODES.objectNode();
    params.put("name", tool.name());
    params.set("arguments", arguments);
    try (Session s = open(era)) {
      try {
        return s.request("tools/call", params, tool.name(), mirrored, wait);
      } catch (ServerError | KeyRefused | NeedsInput e) {
        throw e; // the server said, in protocol, that it did not run the tool
      } catch (NeedsSigningIn | ServiceSignIn.TokenUnavailable e) {
        throw e; // no token for the call, or none after it was refused: the tool did not run
      } catch (CallFailed e) {
        throw e; // the kit's own words: never sent, refused, or sent and may have been carried out
      } catch (NodeError e) {
        throw unreadable(tool, e); // answered, but this node could not read the answer
      }
    }
  }

  /**
   * A tool call whose answer arrived but could not be read here (short of working memory, not
   * JSON, no result): in the kit's words for a request that was sent and may have been carried out.
   */
  private CallFailed unreadable(Tool tool, NodeError why) {
    return CallFailed.sentButUnread(
        CallFailed.Kind.NOT_JSON,
        "The call of the tool '" + tool.name() + "'",
        http.scrub(why.getMessage()),
        0,
        why);
  }

  // ---------------------------------------------------------------- sessions

  /** Requests under one revision: stateless, or a session opened with initialize. */
  private Session open(Era era) throws NodeError {
    if (era == Era.MODERN) return new Session(null, null);
    ObjectNode params = Protocol.NODES.objectNode();
    params.put("protocolVersion", Protocol.LEGACY.getFirst());
    params.putObject("capabilities");
    params.set("clientInfo", clientInfo());
    ObjectNode init = envelope("initialize", params);
    Reply r = post(init, legacyHeaders(null, null), SHORT_WAIT);
    JsonNode result = resultOf(r, "initialize");
    String version = result.path("protocolVersion").asString("");
    if (!Protocol.isLegacy(version)) {
      throw new NodeError(
          "The MCP server answered initialize with the revision '" + version + "', which this node does not speak.");
    }
    String session = r.session;
    ObjectNode note = Protocol.NODES.objectNode();
    note.put("jsonrpc", "2.0");
    note.put("method", "notifications/initialized");
    post(note, legacyHeaders(version, session), SHORT_WAIT);
    return new Session(version, session);
  }

  private final class Session implements AutoCloseable {
    final String version; // null: stateless
    final String id;

    Session(String version, String id) {
      this.version = version;
      this.id = id;
    }

    JsonNode request(String method, ObjectNode params, String name, Map<String, String> extra, Duration wait)
        throws NodeError {
      ObjectNode body;
      Map<String, String> headers;
      if (version == null) {
        body = modernRequest(method, params);
        headers = modernHeaders(method, name);
      } else {
        body = envelope(method, params);
        headers = legacyHeaders(version, id);
      }
      headers.putAll(extra);
      return resultOf(post(body, headers, wait), method);
    }

    /**
     * Ends the session on the server, if it gave one, in one try and without a wait; a server that
     * keeps none says 405.
     */
    @Override
    public void close() {
      if (id == null) return;
      Map<String, String> h = legacyHeaders(version, id);
      KitRequest d = KitRequest.delete(path).idempotent().timeout(SHORT_WAIT);
      h.forEach(d::header);
      keyHeader().forEach(d::secretHeader);
      try (KitAnswer ignored = goodbye.send(d)) {
        // ended
      } catch (NodeError | RuntimeException e) {
        // the server ends idle sessions itself
      }
    }
  }

  // ---------------------------------------------------------------- the wire

  /**
   * A POST marked by what its method does: a request that changes nothing is read-only (sent again
   * after a lost connection, plain words if its answer cannot be read), the initialized
   * notification has the same effect sent twice, and anything else, tools/call above all, is sent
   * once and never again.
   */
  static KitRequest marked(KitRequest r, String method) {
    if (READ_ONLY.contains(method)) return r.readOnly();
    if (method.equals("notifications/initialized")) return r.idempotent();
    return r;
  }

  /** An answer: its HTTP status, the session it names, and the JSON-RPC response in it (or null). */
  private record Reply(int status, String session, JsonNode message) {}

  private ObjectNode envelope(String method, ObjectNode params) {
    ObjectNode r = Protocol.NODES.objectNode();
    r.put("jsonrpc", "2.0");
    r.put("id", ids.incrementAndGet());
    r.put("method", method);
    r.set("params", params);
    return r;
  }

  private ObjectNode modernRequest(String method, ObjectNode params) {
    ObjectNode meta = params.has("_meta") && params.get("_meta").isObject()
        ? (ObjectNode) params.get("_meta")
        : params.putObject("_meta");
    meta.put(Protocol.META_VERSION, Protocol.MODERN);
    meta.putObject(Protocol.META_CAPABILITIES);
    meta.set(Protocol.META_CLIENT, clientInfo());
    return envelope(method, params);
  }

  private static ObjectNode clientInfo() {
    ObjectNode info = Protocol.NODES.objectNode();
    info.put("name", CLIENT_NAME);
    info.put("version", Version.PLUGIN);
    return info;
  }

  private static Map<String, String> modernHeaders(String method, String name) {
    Map<String, String> h = new LinkedHashMap<>();
    h.put("MCP-Protocol-Version", Protocol.MODERN);
    h.put("Mcp-Method", method);
    if (name != null) h.put("Mcp-Name", headerValue(name));
    return h;
  }

  private static Map<String, String> legacyHeaders(String version, String session) {
    Map<String, String> h = new LinkedHashMap<>();
    if (version != null) h.put("MCP-Protocol-Version", version);
    if (session != null) h.put("Mcp-Session-Id", session);
    return h;
  }

  /**
   * Sends one message, once if it is a request that may change something (the kit never sends a
   * POST again once it may have arrived). A 4xx answer is read for the JSON-RPC error in it.
   */
  private Reply post(ObjectNode body, Map<String, String> headers, Duration wait) throws NodeError {
    KitRequest r =
        KitRequest.post(path)
            .header("Accept", "application/json, text/event-stream")
            .timeout(wait)
            .body(Protocol.JSON.writeValueAsBytes(body), "application/json");
    headers.forEach(r::header);
    keyHeader().forEach(r::secretHeader);
    r = marked(r, body.path("method").asString(""));
    JsonNode id = body.get("id");
    try (KitAnswer a = http.send(r)) {
      // only a tool call proves the token: some servers list their tools to anyone
      if (signIn != null && "tools/call".equals(body.path("method").asString(""))) signIn.worked();
      if (id == null) return new Reply(a.status(), a.header("mcp-session-id"), null);
      String type = a.contentType().toLowerCase(Locale.ROOT);
      String text = a.text();
      JsonNode message = type.startsWith("text/event-stream") ? fromEvents(text, id) : parse(text);
      return new Reply(a.status(), a.header("mcp-session-id"), message);
    } catch (CallFailed e) {
      if (e.kind() == CallFailed.Kind.SIGN_IN_REFUSED && signIn != null) {
        throw signInRefused(e.status());
      }
      if (e.kind() == CallFailed.Kind.SIGN_IN_REFUSED) {
        throw new KeyRefused(
            "The MCP server refused the key (" + e.status() + "). Check the key of the MCP server"
                + " service, and whether the server wants it in another header.");
      }
      if (e.kind() == CallFailed.Kind.REFUSED && e.answer() != null) {
        JsonNode message;
        try {
          message = parse(e.answer());
        } catch (NodeError notJson) {
          message = null;
        }
        return new Reply(e.status(), null, message);
      }
      throw e;
    }
  }

  /**
   * The server refused the sign-in's token (401) or what it allows (403). Nothing was done, and a
   * call is never sent again for it (the kit tries a request that changes nothing once more with a
   * renewed token by itself); after a 401 the sign-in is renewed for the next message.
   */
  private KeyRefused signInRefused(int status) throws NodeError {
    if (status == 403) {
      return new KeyRefused(
          "Tick the scope this needs in the service's Sign in window (Settings › Services) and"
              + " sign in again: the MCP server refused the call (403); the sign-in may lack a"
              + " scope, or the account may not be allowed this. Nothing was done.");
    }
    ServiceSignIn.Renewal renewal;
    try {
      renewal = signIn.renewAfterRefusal();
    } catch (ServiceSignIn.TokenUnavailable e) {
      // the call was sent and refused; only the renewal after it could not be had
      return new KeyRefused(
          "Send the message again later: the MCP server refused the sign-in (" + status + "), so"
              + " the tool was not run, and the sign-in could not be renewed now: "
              + http.scrub(e.getCause() == null ? e.getMessage() : e.getCause().getMessage()));
    }
    return switch (renewal) {
      case RENEWED ->
          new KeyRefused(
              "Send the message again: the MCP server refused the sign-in (" + status + "), so the"
                  + " tool was not run, and Modcron has renewed the sign-in.");
      case UNCHANGED ->
          new KeyRefused(
              "Send the message again in a minute, or sign the service in again in Settings ›"
                  + " Services if this goes on: the MCP server refused the sign-in (" + status
                  + "), so the tool was not run, and the sign-in was renewed a moment ago, so it was not"
                  + " renewed again.");
      case CANNOT ->
          new KeyRefused(
              "Sign the service in again in Settings › Services: the MCP server refused its"
                  + " sign-in (" + status + "), so its tools could not be listed.");
      case RENEWED_ONE_REFUSED ->
          new KeyRefused(
              "Sign the service in again in Settings › Services: the MCP server refused the sign-in ("
                  + status + ") even after Modcron renewed it, so the tool was not run.");
    };
  }

  /** A JSON-RPC message in a JSON answer, its parse counted in working memory first. */
  private JsonNode parse(String text) throws NodeError {
    if (text == null || text.isBlank()) return null;
    long cost = TreeCost.of(text);
    if (cost < 0) throw new NodeError("The MCP server's answer is not JSON.");
    MemoryLease lease;
    try {
      lease = memory.reserve(cost);
    } catch (Overloaded e) {
      throw new NodeError(noRoom(text.length(), cost, e));
    }
    try (lease) {
      return Protocol.JSON.readTree(text);
    }
  }

  /** {@code Overloaded.never()}, or null on a server whose Node API does not have it. */
  private static final Method NEVER = neverMethod();

  private static Method neverMethod() {
    try {
      return Overloaded.class.getMethod("never");
    } catch (NoSuchMethodException older) {
      return null;
    }
  }

  /** Whether this server can never give what was asked, as far as it says. */
  private static boolean never(Overloaded refusal) {
    try {
      return NEVER != null && (boolean) NEVER.invoke(refusal);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * Why an answer cannot be read, in this node's own words: the engine's advise trying again,
   * which here would call the tool a second time.
   */
  private static String noRoom(int length, long cost, Overloaded refusal) {
    String answer = "The MCP server's answer (" + (length >> 10) + " KB)";
    long mb = Math.ceilDiv(cost, 1L << 20);
    if (never(refusal)) {
      return answer + " is too large for this server: reading it takes about " + mb
          + " MB of working memory besides the answer itself, more than this server can ever give one node."
          + " Give the server more memory, or have the tool answer with less.";
    }
    return answer + " takes about " + mb
        + " MB of working memory to read, besides the answer itself, and this server cannot give it now."
        + " Give the server more memory (or raise modcron.work.memory), or have the tool"
        + " answer with less.";
  }

  /**
   * The response with this id in an event stream: each event's data lines joined; notifications
   * and other messages before it are passed over.
   */
  private JsonNode fromEvents(String text, JsonNode id) throws NodeError {
    StringBuilder data = new StringBuilder();
    for (String line : (text + "\n\n").split("\r\n|\r|\n", -1)) {
      if (line.isEmpty()) {
        if (!data.isEmpty()) {
          JsonNode m = parse(data.toString());
          data.setLength(0);
          if (m != null && m.isObject() && sameId(m.get("id"), id) && (m.has("result") || m.has("error"))) {
            return m;
          }
        }
      } else if (line.startsWith("data:")) {
        if (!data.isEmpty()) data.append('\n');
        data.append(line.startsWith("data: ") ? line.substring(6) : line.substring(5));
      }
    }
    return null;
  }

  private static boolean sameId(JsonNode a, JsonNode b) {
    return a != null && b != null && a.asString("").equals(b.asString(""));
  }

  /** The result of a request, or its error in words. */
  private static JsonNode resultOf(Reply r, String method) throws NodeError {
    JsonNode m = r.message;
    if (m == null) {
      throw new NodeError(
          "The MCP server answered " + method + " with "
              + (r.status >= 400 ? "status " + r.status : "no response") + " and no JSON-RPC message.");
    }
    JsonNode error = m.get("error");
    if (error != null && error.isObject()) {
      int code = error.path("code").asInt(0);
      String words = error.path("message").asString("(no words)");
      throw new ServerError(code, "The MCP server refused " + method + ": " + words + " (" + code + ").");
    }
    JsonNode result = m.get("result");
    if (result == null || !result.isObject()) {
      throw new NodeError("The MCP server's answer to " + method + " has no result.");
    }
    if ("input_required".equals(result.path("resultType").asString("complete"))) {
      throw new NeedsInput(
          "The MCP server asks for more input before it answers " + method
              + " (a question for the user or a model), which MCP Call does not answer.");
    }
    return result;
  }

  // ---------------------------------------------------------------- headers

  /** A header value as sent: plain if it is safe ASCII, else in the {@code =?base64?...?=} form. */
  static String headerValue(String value) {
    boolean plain = !value.isEmpty() && value.equals(value.strip())
        && !(value.startsWith("=?base64?") && value.endsWith("?="));
    for (int i = 0; plain && i < value.length(); i++) {
      char c = value.charAt(i);
      plain = (c >= 0x20 && c <= 0x7e) || c == '\t';
    }
    return plain
        ? value
        : "=?base64?" + Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8)) + "?=";
  }

  /**
   * The Mcp-Param headers a tool's schema asks for ({@code x-mcp-header} on a property reached
   * through properties only), from the arguments' values.
   *
   * @throws NodeError if the tool's definition breaks the rules for them (the tool is not usable)
   */
  static Map<String, String> mirroredHeaders(Tool tool, JsonNode arguments) throws NodeError {
    Map<String, String> out = new LinkedHashMap<>();
    Set<String> seen = new HashSet<>();
    mirror(tool, tool.inputSchema(), arguments, out, seen, 0);
    return out;
  }

  private static void mirror(Tool tool, JsonNode schema, JsonNode value, Map<String, String> out, Set<String> seen, int depth)
      throws NodeError {
    if (schema == null || !schema.isObject() || depth > SchemaCheck.MAX_DEPTH) return;
    JsonNode properties = schema.get("properties");
    if (properties == null || !properties.isObject()) return;
    for (Map.Entry<String, JsonNode> p : properties.properties()) {
      JsonNode ps = p.getValue();
      JsonNode v = value == null || !value.isObject() ? null : value.get(p.getKey());
      JsonNode name = ps.get("x-mcp-header");
      if (name != null) {
        String n = name.asString("");
        String type = ps.path("type").asString("");
        if (n.isEmpty() || !n.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || !seen.add(n.toLowerCase(Locale.ROOT))
            || !(type.equals("string") || type.equals("integer") || type.equals("boolean"))) {
          throw new NodeError(
              "The MCP server's definition of the tool '" + tool.name() + "' is not usable: its x-mcp-header '" + n
                  + "' on '" + p.getKey() + "' breaks the protocol's rules for it.");
        }
        if (v != null && !v.isNull()) {
          String text = v.isString() ? v.stringValue() : v.isBoolean() ? Boolean.toString(v.asBoolean()) : v.asString();
          out.put("Mcp-Param-" + n, headerValue(text));
        }
      }
      mirror(tool, ps, v, out, seen, depth + 1);
    }
  }

  @Override
  public void close() {
    http.close();
    goodbye.close();
  }
}

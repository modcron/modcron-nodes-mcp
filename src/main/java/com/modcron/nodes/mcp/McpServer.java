// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HttpReply;
import com.modcron.node.HttpRequest;
import com.modcron.node.MemoryEstimate;
import com.modcron.node.MemoryLease;
import com.modcron.node.MemberGone;
import com.modcron.node.NodeError;
import com.modcron.node.Overloaded;
import com.modcron.node.PendingReply;
import com.modcron.node.TriggerDisabled;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * One MCP endpoint's protocol: each HTTP request to its path, from the checks every request passes
 * (origin, key, method, headers, version) to the answer. Stateless: nothing is kept between
 * requests but the calls-per-minute count. A tool call is handed to the node that offers it (an MCP
 * Tool, or the MCP Bridge of a remote tool) and answered when the flow replies; everything else is
 * answered at once.
 */
final class McpServer {
  /** The largest request body read; an agent's call is far smaller. */
  static final int MAX_BODY_BYTES = 1024 * 1024;

  private final EndpointHost host;
  private final CallLimit limit;
  private final LongSupplier nanos;

  /** The nodes already warned about as left out for a duplicate name. */
  private final Set<String> warnedDuplicates = java.util.concurrent.ConcurrentHashMap.newKeySet();

  McpServer(EndpointHost host) {
    this(host, System::nanoTime);
  }

  McpServer(EndpointHost host, LongSupplier nanos) {
    this.host = host;
    this.nanos = nanos;
    this.limit = new CallLimit(host.settings().callsPerMinuteOrDefault(), nanos.getAsLong());
  }

  /** The revision a request is answered under: stateless, or opened with initialize. */
  private record Era(boolean modern, String version) {}

  void handle(HttpRequest request, PendingReply reply) {
    try {
      HttpReply refused = refusal(request);
      if (refused != null) {
        reply.send(refused);
        return;
      }
      answer(request, reply);
    } catch (RuntimeException e) {
      host.log().error("The MCP endpoint could not answer a request", e);
      reply.send(json(500, Protocol.error(null, Protocol.INTERNAL_ERROR, "The endpoint failed to answer.")));
    }
  }

  /** The answer to a request refused before its body is read, or null to go on. */
  private HttpReply refusal(HttpRequest request) {
    McpEndpoint settings = host.settings();
    String origin = request.header("origin");
    if (origin != null && !originAllowed(origin, settings.allowedOriginsOrNone())) {
      return json(
          403,
          Protocol.error(
              null,
              Protocol.INVALID_REQUEST,
              "Requests from the web page " + origin + " are not allowed. If it should be, add"
                  + " it to the endpoint's allowed origins."));
    }
    if (!keyMatches(request.header("authorization"), settings.key())) {
      return json(
          401,
          Protocol.error(
              null,
              Protocol.UNAUTHORIZED,
              "No key or a wrong key. Send the endpoint's key as 'Authorization: Bearer <key>'."));
    }
    if (!"POST".equals(request.method())) {
      // the stateless revision has no GET stream and no sessions to DELETE
      return new HttpReply(
          405,
          Map.of("Allow", "POST", "Content-Type", "application/json"),
          Protocol.error(null, Protocol.INVALID_REQUEST, "This endpoint takes POST only.")
              .toString()
              .getBytes(StandardCharsets.UTF_8));
    }
    String declared = request.header("content-length");
    if (declared != null && declared.strip().matches("\\d{1,18}") && Long.parseLong(declared.strip()) > MAX_BODY_BYTES) {
      return tooLarge();
    }
    return null;
  }

  private static HttpReply tooLarge() {
    return json(
        413,
        Protocol.error(
            null,
            Protocol.INVALID_REQUEST,
            "The request is larger than " + MAX_BODY_BYTES / 1024 + " KB, which this endpoint takes at most."));
  }

  private void answer(HttpRequest request, PendingReply reply) {
    // the body as text (one copy; HttpRequest.body() would copy the bytes again just to count them)
    String text = request.bodyText();
    if (utf8Length(text) > MAX_BODY_BYTES) {
      reply.send(tooLarge());
      return;
    }
    long cost = TreeCost.of(text); // counted with a streaming pass that builds nothing
    if (cost < 0) {
      reply.send(json(400, Protocol.error(null, Protocol.PARSE_ERROR, "The body is not JSON.")));
      return;
    }
    HeldMemory held;
    try {
      // the body's text and its parsed tree; for a tool call, held until the call ends, since its
      // arguments (a part of the tree) are in the flow until then
      held = new HeldMemory(host.memory().reserve(MemoryEstimate.text(text.length()) + cost));
    } catch (Overloaded e) {
      reply.send(shortOfMemory());
      return;
    }
    try (held) {
      JsonNode body;
      try {
        body = Protocol.JSON.readTree(text);
      } catch (RuntimeException e) {
        reply.send(json(400, Protocol.error(null, Protocol.PARSE_ERROR, "The body is not JSON.")));
        return;
      }
      answer(request, body, reply, held);
    }
  }

  /**
   * A request's working memory: given back when the request is answered, or, once handed over to a
   * tool call, when that call ends (whichever thread ends it), exactly once.
   */
  static final class HeldMemory implements AutoCloseable {
    private final MemoryLease lease;
    private final java.util.concurrent.atomic.AtomicBoolean released =
        new java.util.concurrent.atomic.AtomicBoolean();
    private volatile boolean handedOver;

    HeldMemory(MemoryLease lease) {
      this.lease = lease;
    }

    void handOver() {
      handedOver = true;
    }

    void release() {
      if (released.compareAndSet(false, true)) lease.close();
    }

    /** At the end of the request's handling: given back unless a tool call holds it. */
    @Override
    public void close() {
      if (!handedOver) release();
    }
  }

  static HttpReply shortOfMemory() {
    return new HttpReply(
        503,
        Map.of("Retry-After", "5", "Content-Type", "application/json"),
        Protocol.error(
                null,
                Protocol.INTERNAL_ERROR,
                "The server is short of memory just now and did not take the request. Try again in a"
                    + " few seconds.")
            .toString()
            .getBytes(StandardCharsets.UTF_8));
  }

  private void answer(HttpRequest request, JsonNode body, PendingReply reply, HeldMemory held) {
    if (body == null || !body.isObject()) {
      reply.send(
          json(
              400,
              Protocol.error(
                  null,
                  Protocol.INVALID_REQUEST,
                  body != null && body.isArray()
                      ? "Batches are not taken: send one JSON-RPC message per request."
                      : "The body is not a JSON-RPC message.")));
      return;
    }
    JsonNode id = body.get("id");
    JsonNode methodNode = body.get("method");
    if (methodNode == null) {
      if (id != null && (body.has("result") || body.has("error"))) {
        reply.send(HttpReply.status(202)); // a response to a request this server never sends
      } else {
        reply.send(json(400, Protocol.error(id, Protocol.INVALID_REQUEST, "The message has no method.")));
      }
      return;
    }
    if (!methodNode.isString() || !"2.0".equals(body.path("jsonrpc").asString(""))) {
      reply.send(json(400, Protocol.error(id, Protocol.INVALID_REQUEST, "This is not a JSON-RPC 2.0 request.")));
      return;
    }
    String method = methodNode.stringValue();
    if (id == null || id.isNull()) {
      reply.send(HttpReply.status(202)); // a notification: nothing to answer
      return;
    }
    if (!id.isString() && !id.isIntegralNumber()) {
      reply.send(json(400, Protocol.error(null, Protocol.INVALID_REQUEST, "The id is a string or an integer.")));
      return;
    }
    JsonNode params = body.path("params");
    Era era;
    if ("initialize".equals(method)) {
      era = new Era(false, null);
    } else {
      Object e = era(request, id, method, params);
      if (e instanceof HttpReply r) {
        reply.send(r);
        return;
      }
      era = (Era) e;
    }
    if (era.modern()) {
      switch (method) {
        case "server/discover" -> reply.send(ok(id, era, discover()));
        case "tools/list" -> reply.send(ok(id, era, toolsList(true)));
        case "tools/call" -> call(id, era, params, reply, held);
        default ->
            reply.send(json(404, Protocol.error(id, Protocol.METHOD_NOT_FOUND, "No method " + method + " here.")));
      }
    } else {
      switch (method) {
        case "initialize" -> reply.send(ok(id, era, initialize(params)));
        case "ping" -> reply.send(ok(id, era, Protocol.NODES.objectNode()));
        case "tools/list" -> reply.send(ok(id, era, toolsList(false)));
        case "tools/call" -> call(id, era, params, reply, held);
        default ->
            reply.send(json(200, Protocol.error(id, Protocol.METHOD_NOT_FOUND, "No method " + method + " here.")));
      }
    }
  }

  /**
   * The revision of a request other than initialize, or the refusal: the stateless revision names
   * itself in {@code _meta} and must repeat itself in the headers; an earlier one names itself in
   * the MCP-Protocol-Version header, or by sending none.
   */
  private Object era(HttpRequest request, JsonNode id, String method, JsonNode params) {
    JsonNode meta = params.path("_meta");
    JsonNode metaVersion = meta.get(Protocol.META_VERSION);
    String header = request.header(Protocol.H_VERSION);
    if (metaVersion == null) {
      if (header == null) {
        return new Era(false, Protocol.NO_HEADER_VERSION);
      }
      if (Protocol.isLegacy(header.strip())) {
        return new Era(false, header.strip());
      }
      if (Protocol.isModern(header.strip())) {
        return json(
            400,
            Protocol.error(
                id,
                Protocol.INVALID_PARAMS,
                "params._meta has no '" + Protocol.META_VERSION + "', which every request of " + Protocol.MODERN + " carries."));
      }
      return unsupported(id, header.strip());
    }
    String version = metaVersion.asString("");
    if (!Protocol.isModern(version)) {
      return unsupported(id, version);
    }
    if (header == null || !header.strip().equals(version)) {
      return mismatch(id, "The MCP-Protocol-Version header (" + header + ") does not match params._meta (" + version + ").");
    }
    String methodHeader = request.header(Protocol.H_METHOD);
    if (methodHeader == null || !methodHeader.strip().equals(method)) {
      return mismatch(id, "The Mcp-Method header (" + methodHeader + ") does not match the method (" + method + ").");
    }
    if ("tools/call".equals(method)) {
      String nameHeader = request.header(Protocol.H_NAME);
      String name = params.path("name").asString(null);
      String decoded = nameHeader == null ? null : decodeHeader(nameHeader.strip());
      if (decoded == null || !decoded.equals(name)) {
        return mismatch(id, "The Mcp-Name header does not match params.name.");
      }
    }
    if (!meta.path(Protocol.META_CAPABILITIES).isObject()) {
      return json(
          400,
          Protocol.error(
              id,
              Protocol.INVALID_PARAMS,
              "params._meta has no '" + Protocol.META_CAPABILITIES + "', which every request of " + Protocol.MODERN + " carries."));
    }
    return new Era(true, version);
  }

  private static HttpReply unsupported(JsonNode id, String requested) {
    ObjectNode data = Protocol.NODES.objectNode();
    ArrayNode supported = data.putArray("supported");
    Protocol.SUPPORTED.forEach(supported::add);
    data.put("requested", requested);
    return json(
        400,
        Protocol.error(id, Protocol.UNSUPPORTED_VERSION, "Unsupported protocol version: " + requested + ".", data));
  }

  private static HttpReply mismatch(JsonNode id, String words) {
    return json(400, Protocol.error(id, Protocol.HEADER_MISMATCH, "Header mismatch: " + words));
  }

  /** A header value as sent, or its decoded text when it is in the {@code =?base64?...?=} form. */
  static String decodeHeader(String value) {
    if (value.startsWith("=?base64?") && value.endsWith("?=") && value.length() >= 11) {
      try {
        return new String(
            Base64.getDecoder().decode(value.substring(9, value.length() - 2)), StandardCharsets.UTF_8);
      } catch (IllegalArgumentException e) {
        return null;
      }
    }
    return value;
  }

  private ObjectNode discover() {
    ObjectNode r = Protocol.NODES.objectNode();
    ArrayNode versions = r.putArray("supportedVersions");
    Protocol.SUPPORTED.forEach(versions::add);
    r.set("capabilities", capabilities());
    putInstructions(r);
    cacheable(r);
    return r;
  }

  private ObjectNode initialize(JsonNode params) {
    String asked = params.path("protocolVersion").asString("");
    ObjectNode r = Protocol.NODES.objectNode();
    r.put("protocolVersion", Protocol.isLegacy(asked) ? asked : Protocol.LEGACY.getFirst());
    r.set("capabilities", capabilities());
    r.set("serverInfo", serverInfo());
    putInstructions(r);
    return r;
  }

  private static ObjectNode capabilities() {
    ObjectNode c = Protocol.NODES.objectNode();
    c.putObject("tools").put("listChanged", false);
    return c;
  }

  private void putInstructions(ObjectNode r) {
    String d = host.settings().description();
    if (d != null && !d.isBlank()) {
      r.put("instructions", d.strip());
    }
  }

  /**
   * The list is read from the server at each request, so it is never stale: no caching asked for.
   * Private: it sits behind the endpoint's key.
   */
  private static void cacheable(ObjectNode r) {
    r.put("ttlMs", 0);
    r.put("cacheScope", "private");
  }

  private ObjectNode serverInfo() {
    ObjectNode info = Protocol.NODES.objectNode();
    String name = host.settings().name();
    info.put("name", name == null || name.isBlank() ? Protocol.SERVER_NAME : name.strip());
    info.put("version", Version.PLUGIN);
    return info;
  }

  /**
   * The tools offered now: the enabled MCP Tool members and the bridges' remote tools that are
   * available, by name, the first of each name (the draft check refuses a name offered twice; this
   * holds when it could not see both).
   */
  List<OfferedTool> tools() {
    List<OfferedTool> enabled = new ArrayList<>();
    List<OfferedTool> all = new ArrayList<>(host.members());
    all.addAll(host.bridged());
    for (OfferedTool t : all) {
      if (t.enabled() && t.unavailable() == null && ToolSchemas.TOOL_NAME.matcher(t.name()).matches()) {
        enabled.add(t);
      }
    }
    enabled.sort(Comparator.comparing(OfferedTool::name).thenComparing(OfferedTool::nodeId));
    Set<String> names = new HashSet<>();
    List<OfferedTool> tools = new ArrayList<>();
    for (OfferedTool t : enabled) {
      if (names.add(t.name())) {
        tools.add(t);
      } else if (warnedDuplicates.add(t.nodeId() + " " + t.name())) { // once per left-out tool, not per request
        host.log()
            .warn(
                "Two tools on this endpoint are called '"
                    + t.name()
                    + "': only the first is offered; the one of '"
                    + t.nodeName()
                    + "' is left out.");
      }
    }
    return tools;
  }

  /** Why a tool of this name is not offered now though a bridge has it ticked, or null. */
  private String unavailable(String name) {
    for (OfferedTool t : host.bridged()) {
      if (t.enabled() && t.name().equals(name) && t.unavailable() != null) return t.unavailable();
    }
    return null;
  }

  private ObjectNode toolsList(boolean modern) {
    ObjectNode r = Protocol.NODES.objectNode();
    ArrayNode list = r.putArray("tools");
    for (OfferedTool t : tools()) {
      list.add(t.definition());
    }
    if (modern) {
      cacheable(r);
    }
    return r;
  }

  private void call(JsonNode id, Era era, JsonNode params, PendingReply reply, HeldMemory held) {
    JsonNode nameNode = params.get("name");
    if (nameNode == null || !nameNode.isString()) {
      reply.send(json(era.modern() ? 400 : 200, Protocol.error(id, Protocol.INVALID_PARAMS, "tools/call needs params.name, the tool's name.")));
      return;
    }
    String name = nameNode.stringValue();
    OfferedTool member = null;
    for (OfferedTool t : tools()) {
      if (t.name().equals(name)) {
        member = t;
        break;
      }
    }
    if (member == null) {
      String why = unavailable(name);
      if (why != null) {
        reply.send(ok(id, era, Protocol.toolError(why))); // an agent with an older list: told in words
        return;
      }
      reply.send(json(era.modern() ? 400 : 200, Protocol.error(id, Protocol.INVALID_PARAMS, "Unknown tool: " + name)));
      return;
    }
    JsonNode arguments = params.get("arguments");
    if (arguments == null || arguments.isNull()) {
      arguments = Protocol.NODES.objectNode();
    }
    List<String> wrong = member.check(arguments);
    if (!wrong.isEmpty()) {
      // refused before the limit is counted: a model correcting its arguments uses up no calls
      reply.send(
          ok(id, era, Protocol.toolError("The tool was not run: " + String.join(" ", wrong))));
      return;
    }
    long wait = limit.take(nanos.getAsLong());
    if (wait > 0) {
      reply.send(
          ok(
              id,
              era,
              Protocol.toolError(
                  "Too many calls: this endpoint takes "
                      + limit.perMinute()
                      + " a minute. The tool was not run; try again in "
                      + wait
                      + " s.")));
      return;
    }
    ToolCaller caller =
        new ToolCaller(reply, result -> envelope(id, era, result), member, host.memory(), held::release);
    try {
      // the arguments' tree goes to the flow as it is (no copy): from here the engine counts it as
      // the message's payload
      held.handOver(); // from here the caller gives it back, once the call ends
      member.call(arguments, Duration.ofSeconds(member.waitSeconds()), caller);
    } catch (Overloaded e) {
      held.release();
      reply.send(
          ok(
              id,
              era,
              Protocol.toolError(
                  "The tool '" + name + "' is busy and did not take the call. Try again in a few seconds.")));
    } catch (MemberGone e) {
      held.release();
      reply.send(
          ok(
              id,
              era,
              Protocol.toolError(
                  "The tool '" + name + "' was changed just now and did not run. List the tools"
                      + " again, then call it.")));
    } catch (TriggerDisabled e) {
      held.release();
      reply.send(
          ok(id, era, Protocol.toolError("The tool '" + name + "' is switched off and did not run.")));
    } catch (NodeError e) {
      held.release(); // the node did not take the call: it did not run
      reply.send(
          ok(id, era, Protocol.toolError("The tool '" + name + "' did not take the call: " + e.getMessage())));
    } catch (RuntimeException e) {
      held.release(); // the call was not taken: nobody else gives it back (handle() answers 500)
      throw e;
    }
  }

  /** A result, with what the stateless revision asks of every result. */
  private HttpReply ok(JsonNode id, Era era, ObjectNode result) {
    return json(200, envelope(id, era, result));
  }

  /** The JSON-RPC response carrying a result. */
  private ObjectNode envelope(JsonNode id, Era era, ObjectNode result) {
    if (era.modern()) {
      result.put("resultType", "complete");
      ObjectNode meta = result.has("_meta") && result.get("_meta").isObject()
          ? (ObjectNode) result.get("_meta")
          : result.putObject("_meta");
      meta.set(Protocol.META_SERVER, serverInfo());
    }
    return Protocol.result(id, result);
  }

  /** The answer as UTF-8 JSON, written once to bytes (no text copy on the way). */
  static HttpReply json(int status, JsonNode body) {
    return new HttpReply(
        status, Map.of("Content-Type", "application/json"), Protocol.JSON.writeValueAsBytes(body));
  }

  /** A text's length in UTF-8 bytes, counted without encoding it. */
  static long utf8Length(String s) {
    long n = 0;
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x80) n++;
      else if (c < 0x800) n += 2;
      else if (Character.isHighSurrogate(c)) {
        n += 4;
        i++;
      } else n += 3;
    }
    return n;
  }

  static boolean keyMatches(String authorization, String key) {
    if (key != null) key = key.strip(); // a key pasted with a trailing newline still matches
    if (key == null || key.isEmpty() || authorization == null) return false;
    String a = authorization.strip();
    if (a.length() < 7 || !a.substring(0, 7).equalsIgnoreCase("Bearer ")) return false;
    byte[] given = a.substring(7).strip().getBytes(StandardCharsets.UTF_8);
    return MessageDigest.isEqual(given, key.getBytes(StandardCharsets.UTF_8));
  }

  static boolean originAllowed(String origin, List<String> allowed) {
    String o = canonicalOrigin(origin);
    for (String a : allowed) {
      if (a != null && !a.isBlank() && canonicalOrigin(a).equals(o)) return true;
    }
    return false;
  }

  private static String canonicalOrigin(String origin) {
    String o = origin.strip().toLowerCase(Locale.ROOT);
    while (o.endsWith("/")) o = o.substring(0, o.length() - 1);
    return o;
  }
}

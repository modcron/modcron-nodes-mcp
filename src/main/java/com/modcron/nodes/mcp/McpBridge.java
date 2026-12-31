// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Choice;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.FormView;
import com.modcron.node.HeldCaller;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Problem;
import com.modcron.node.Registration;
import com.modcron.node.Served;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "mcp-bridge",
    name = "MCP Bridge",
    category = "ai",
    icon = "arrows-exchange",
    takesOutsideInput = true,
    replyConnector = true,
    description =
        "Offers tools of another MCP server (an MCP server service) on an MCP endpoint, so AI"
            + " agents call them through a flow. Tick the MCP server's tools to offer; none is offered"
            + " until ticked. Each keeps its name on the MCP server, description, input schema and hints,"
            + " with the name prefix in front. Each call is one message: the payload is the"
            + " agent's arguments, and the tags say which tool: mcp-tool:<its name on the MCP"
            + " server>, mcp-name:<the name the agent called> and mcp-server:<the MCP server"
            + " service>. Wire it to an MCP Call whose tool comes from the message, and that MCP"
            + " Call to this node's reply connector: the agent gets the MCP server tool's result as it"
            + " is. Nodes between them may change the arguments, log the call or refuse it. The"
            + " arguments are checked against the tool's input schema on the MCP server before the flow sees"
            + " them. The MCP server's tool list is read at start and then every few minutes; while the server"
            + " cannot be reached the last list read is offered, and the node's alarm says why.")
public class McpBridge
    implements TriggerNode<McpBridge.Config>, Triggerable<McpBridge.Config>, Served<McpBridge.Config> {

  public record Config(
      @Field(
              label = "Endpoint",
              kind = FieldKind.SERVICE,
              serviceType = "mcp-endpoint",
              required = true,
              help = "The MCP endpoint the tools are offered on.")
          String endpoint,
      @Field(
              label = "Server",
              kind = FieldKind.SERVICE,
              serviceType = "mcp-server",
              required = true,
              help = "The MCP server whose tools are offered.")
          String server,
      @Field(
              label = "Tools",
              kind = FieldKind.MULTISELECT,
              optionsFrom = "tools",
              optionsDependOn = {"server"},
              help =
                  "The MCP server's tools to offer, chosen from the list read from it. A tool"
                      + " marked 'changes things' does not say it only reads: it may place an"
                      + " order, send or delete. None ticked: nothing is offered.")
          List<String> tools,
      @Field(
              label = "Name prefix",
              help =
                  "Put in front of each tool's name, such as broker_: agents then call get_quote as"
                      + " broker_get_quote. Needed when two servers on one endpoint have a tool of the"
                      + " same name. Letters, digits, '_', '-' or '.'. The MCP server gets its"
                      + " own name.")
          String prefix,
      @Field(
              label = "Wait time (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "30",
              help =
                  "How long the agent waits for the reply, 1 to 300 seconds. With no reply by"
                      + " then it is told the tool did not answer in time. Above the flows"
                      + " listener's own wait (30 s by default) the listener answers first. Give"
                      + " the MCP Call a shorter wait, so its words reach the agent in time.")
          Integer waitSeconds,
      @Field(
              label = "Read the tools every (minutes)",
              kind = FieldKind.NUMBER,
              defaultValue = "5",
              help =
                  "How often the MCP server's tool list is read again, 1 to 1440 minutes: a tool changed or"
                      + " gone on the server is seen at the next read.")
          Integer readMinutes) {

    int waitSecondsOrDefault() {
      return waitSeconds == null ? DEFAULT_WAIT_SECONDS : waitSeconds;
    }

    int readMinutesOrDefault() {
      return readMinutes == null ? DEFAULT_READ_MINUTES : readMinutes;
    }

    String prefixStripped() {
      return prefix == null ? "" : prefix.strip();
    }

    /** The ticked names on the MCP server, in their order, each once. */
    List<String> ticked() {
      Set<String> names = new LinkedHashSet<>();
      if (tools != null) {
        for (String t : tools) if (t != null && !t.isBlank()) names.add(t.strip());
      }
      return List.copyOf(names);
    }

    /** The names agents see: the prefix and each ticked name. */
    List<String> offered() {
      List<String> names = new ArrayList<>();
      for (String t : ticked()) names.add(prefixStripped() + t);
      return names;
    }
  }

  /**
   * As MCP Tool's: the flows listener's own wait (30 s by default) ends a longer one; MCP Call's
   * wait for new nodes is shorter, so its words reach the agent in time.
   */
  static final int DEFAULT_WAIT_SECONDS = 30;

  static final int DEFAULT_READ_MINUTES = 5;
  static final int MAX_READ_MINUTES = 1440;

  /** The prefix's own rule: name characters, short enough to leave room for the name on the MCP server. */
  static final java.util.regex.Pattern PREFIX = java.util.regex.Pattern.compile("[A-Za-z0-9_.-]{0,64}");

  /** The tag prefixes of a call's message: the bridge's contract with the flows built on it. */
  static final String TAG_TOOL = "mcp-tool:";

  static final String TAG_NAME = "mcp-name:";
  static final String TAG_SERVER = "mcp-server:";

  /** The shown field that names what a bridge offers, for its endpoint's other members' checks. */
  static final String SHOWN_OFFERS = "offers";

  /** The largest saved list read back at start; a larger one is not kept. */
  static final long MAX_SAVED_BYTES = 4L << 20;

  /** At most this many alarm characters: what to do first. */
  private static final int ALARM_CHARS = 200;

  private volatile Registration reads;

  private volatile Registration retries;

  /** How often a failed read is looked at again; the first retry comes after it. */
  static final Duration RETRY_TICK = Duration.ofMinutes(1);

  /** The longest wait before a failed read is tried again (the interval wins when shorter). */
  static final Duration MAX_RETRY_WAIT = Duration.ofMinutes(5);

  private final java.util.concurrent.atomic.AtomicBoolean reading = new java.util.concurrent.atomic.AtomicBoolean();

  /** Since when reads fail (null: the last read worked), when to try again, and the wait before it. */
  private volatile Instant troubleSince;

  private volatile Instant nextTry;
  private volatile Duration retryWait;

  /** Counted down at stop: ends a wait between tries of a read. */
  private final java.util.concurrent.CountDownLatch stopping = new java.util.concurrent.CountDownLatch(1);
  private volatile String namespaceId;
  private volatile String nodeId;

  @Override
  public JsonNode shown(Config config) {
    ObjectNode shown = Protocol.JSON.valueToTree(config);
    ArrayNode offers = shown.putArray(SHOWN_OFFERS);
    for (String name : config.offered()) offers.add(name);
    return shown;
  }

  @Override
  public void start(TriggerHost<Config> host) {
    namespaceId = host.node().namespaceId();
    nodeId = host.node().id();
    BridgeTools.Listing saved = readSaved(host);
    BridgeTools.claim(namespaceId, nodeId, this, saved);
    status(host, saved);
    // the first read at once (after start returns), then at the interval
    reads = host.schedule()
        .every(Duration.ofMinutes(host.config().readMinutesOrDefault()), Instant.EPOCH, run -> read(host));
    // after a failed read, tries again sooner than the interval: a server down for a moment, a key
    // corrected. Due now as well: after an enable the engine runs no tick at once, so the retry
    // tick's first, a minute on, reads then; after a deploy, a reset or a server start the read at
    // once comes first and clears it.
    nextTry = host.now();
    retries = host.schedule().every(RETRY_TICK, run -> {
      Instant next = nextTry;
      // half a tick early counts: the ticks keep their own beat, so a try due a little after one
      // is not left to the next
      if (next != null && !host.now().isBefore(next.minus(RETRY_TICK.dividedBy(2)))) read(host);
    });
  }

  @Override
  public void stop(TriggerHost<Config> host) {
    stopping.countDown();
    Registration r = reads;
    if (r != null) r.close();
    Registration t = retries;
    if (t != null) t.close();
    if (namespaceId != null) BridgeTools.remove(namespaceId, nodeId, this);
  }

  /**
   * One read of the MCP server's tool list: the ticked tools it has go to the endpoint, and are saved. One read
   * at a time: a tick that comes while one is under way does nothing.
   */
  void read(TriggerHost<Config> host) {
    if (!reading.compareAndSet(false, true)) return;
    try {
      readNow(host);
    } finally {
      reading.set(false);
    }
  }

  private void readNow(TriggerHost<Config> host) {
    Config config = host.config();
    BridgeTools.Listing listing;
    try {
      RemoteServer server = host.service(config.server(), RemoteServer.class);
      if (server == null) throw new NodeError("There is no MCP server service called '" + config.server() + "'.");
      McpClient.Tools tools;
      try (McpClient client = client(host, config.server(), server)) {
        tools = client.tools(client.era());
      }
      listing = listingOf(config, tools, host.now());
    } catch (NodeError e) {
      if (stopping.getCount() == 0) { // stopped meanwhile: a new instance says what it finds
        host.log().info("A read of the tools of the MCP server '" + config.server() + "' ended: the node was stopped.");
        return;
      }
      failed(host, config, e);
      return;
    }
    BridgeTools.Listing before = BridgeTools.get(namespaceId, nodeId);
    if (!BridgeTools.replace(namespaceId, nodeId, this, listing)) {
      host.log().info("A read of the tools of the MCP server '" + config.server() + "' ended after this node was"
          + " stopped; its list is dropped.");
      return;
    }
    Instant troubled = troubleSince;
    troubleSince = null;
    nextTry = null;
    retryWait = null;
    if (troubled != null) {
      host.log().info("The tools of the MCP server '" + config.server() + "' can be read again (they could not be"
          + " read from " + when(troubled) + ").");
    }
    if (before.readAt() == null || !before.tools().equals(listing.tools()) || !before.gone().equals(listing.gone())) {
      save(host, config, listing); // written only when it changed: a read every few minutes, a file kept
      host.log().info("Read the tools of the MCP server '" + config.server() + "': " + listing.tools().size() + " of "
          + config.ticked().size() + " ticked are offered.");
    }
    if (listing.gone().isEmpty()) {
      host.clearAlarm();
    } else {
      host.alarm(alarmWords("Untick or check the tools the MCP server '" + config.server() + "' no longer lists: "
          + String.join(", ", listing.gone()) + ". They are not offered."));
    }
    status(host, listing);
  }

  /**
   * A read that failed: the alarm says what to check, the next try comes sooner than the interval
   * (1, 2, 4, then every 5 minutes), and the log says so once, when the trouble begins.
   */
  private void failed(TriggerHost<Config> host, Config config, NodeError e) {
    BridgeTools.Listing last = BridgeTools.get(namespaceId, nodeId);
    String offered = last.readAt() == null
        ? "Nothing is offered until a read works."
        : "The list read " + when(last.readAt()) + " is offered meanwhile.";
    Duration wait = retryWait == null ? RETRY_TICK : retryWait.multipliedBy(2);
    if (wait.compareTo(MAX_RETRY_WAIT) > 0) wait = MAX_RETRY_WAIT;
    retryWait = wait;
    nextTry = host.now().plus(wait);
    String first = signInEnded(host, config, e)
        ? "Sign in to the MCP server service '" + config.server() + "' again (Settings › Services): its tools could not be read;"
        : "Check the MCP server service '" + config.server() + "': its tools could not be read;";
    host.alarm(alarmWords(first + " next try by " + when(nextTry) + ". " + offered + " " + e.getMessage()));
    if (troubleSince == null) {
      troubleSince = host.now();
      host.log().warn("Read the tools of the MCP server '" + config.server() + "': they could not be read, and the"
          + " node tries again within " + MAX_RETRY_WAIT.toMinutes() + " minutes: " + e.getMessage());
    }
  }

  /**
   * The service signs in and its sign-in no longer works: it needs signing in, or the server refused
   * its token (401) even after a renewal. Not a refusal for want of a right (403), which signing in
   * the same way does not cure.
   */
  private static boolean signInEnded(TriggerHost<Config> host, Config config, NodeError e) {
    if (e instanceof com.modcron.node.NeedsSigningIn) return true;
    if (!(e instanceof McpClient.KeyRefused) || String.valueOf(e.getMessage()).contains("(403)")) return false;
    try {
      RemoteServer server = host.service(config.server(), RemoteServer.class);
      return server != null && server.signsIn();
    } catch (NodeError other) {
      return other instanceof com.modcron.node.NeedsSigningIn;
    }
  }

  /** A time for people: to the minute, in UTC. */
  static String when(Instant t) {
    return WHEN.format(t);
  }

  private static final java.time.format.DateTimeFormatter WHEN =
      java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(java.time.ZoneOffset.UTC);

  /**
   * A client for reading the list, with the trigger's own waits between tries (only a processing
   * node's handler has the host's), which a stop ends.
   */
  private McpClient client(TriggerHost<Config> host, String serviceName, RemoteServer server) throws NodeError {
    return McpClient.forNode(host, serviceName, server, d -> {
      if (stopping.await(d.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS)) {
        throw new InterruptedException("The MCP Bridge is stopping");
      }
    });
  }

  static BridgeTools.Listing listingOf(Config config, McpClient.Tools tools, Instant now) {
    List<BridgeTools.Remote> offered = new ArrayList<>();
    List<String> gone = new ArrayList<>();
    for (String name : config.ticked()) {
      McpClient.Tool t = tools.find(name);
      if (t == null) gone.add(name);
      else offered.add(new BridgeTools.Remote(name, t.definition()));
    }
    return new BridgeTools.Listing(List.copyOf(offered), List.copyOf(gone), now);
  }

  private static void status(TriggerHost<Config> host, BridgeTools.Listing listing) {
    int ticked = host.config().ticked().size();
    if (listing.readAt() == null) {
      host.statusText("No list read yet from '" + host.config().server() + "': nothing is offered.");
    } else {
      host.statusText("Offers " + listing.tools().size() + " of " + ticked + " ticked tools; read " + when(listing.readAt()) + ".");
    }
  }

  static String alarmWords(String words) {
    return words.length() <= ALARM_CHARS ? words : McpCall.cut(words, ALARM_CHARS - 1) + "…";
  }

  // ---------------------------------------------------------------- the last list, kept

  /** The file of this node's last list, in its namespace's plugin folder. */
  private static Path savedFile(TriggerHost<Config> host) throws NodeError {
    String id = host.node().id().replaceAll("[^A-Za-z0-9_.-]", "_");
    return host.pluginData().resolve("mcp-bridge").resolve(id + ".json");
  }

  /**
   * The list saved by an earlier run, when it was read from the same server address for the same
   * ticked tools; otherwise none. A list that cannot be read back is said in the log and dropped.
   */
  static BridgeTools.Listing readSaved(TriggerHost<Config> host) {
    Path file;
    try {
      file = savedFile(host);
    } catch (NodeError e) {
      return BridgeTools.Listing.NONE; // a server that keeps no plugin data: nothing kept, nothing to say
    }
    try {
      if (!Files.isRegularFile(file) || Files.size(file) > MAX_SAVED_BYTES) return BridgeTools.Listing.NONE;
      JsonNode saved = Protocol.JSON.readTree(Files.readAllBytes(file));
      boolean sameServer;
      try {
        sameServer = saved.path("address").asString("").equals(addressOf(host));
      } catch (com.modcron.node.NeedsSigningIn signedOut) {
        // its settings are not handed out until it is signed in again: the list kept for the same
        // service is offered meanwhile, and the first good read after the sign-in replaces it
        sameServer = saved.path("service").asString("").equals(host.config().server().strip());
      }
      if (!sameServer || !saved.path("ticked").equals(Protocol.JSON.valueToTree(host.config().ticked()))) {
        return BridgeTools.Listing.NONE;
      }
      List<BridgeTools.Remote> tools = new ArrayList<>();
      for (JsonNode t : saved.path("tools")) {
        tools.add(new BridgeTools.Remote(t.path("name").asString(""), t));
      }
      List<String> gone = new ArrayList<>();
      for (JsonNode g : saved.path("gone")) gone.add(g.asString(""));
      return new BridgeTools.Listing(List.copyOf(tools), List.copyOf(gone), Instant.parse(saved.path("readAt").asString()));
    } catch (NodeError | IOException | RuntimeException e) {
      host.log().warn("The tools list kept from the last run could not be read back, so none is offered until a read works: " + e.getMessage());
      return BridgeTools.Listing.NONE;
    }
  }

  private static String addressOf(TriggerHost<Config> host) throws NodeError {
    RemoteServer server = host.service(host.config().server(), RemoteServer.class);
    return server == null || server.url() == null ? "" : server.url().strip();
  }

  private static void save(TriggerHost<Config> host, Config config, BridgeTools.Listing listing) {
    Path file;
    try {
      file = savedFile(host);
    } catch (NodeError e) {
      return; // a server that keeps no plugin data: the list lives as long as the node
    }
    try {
      ObjectNode saved = Protocol.NODES.objectNode();
      saved.put("address", addressOf(host));
      saved.put("service", config.server().strip());
      saved.set("ticked", Protocol.JSON.valueToTree(config.ticked()));
      saved.put("readAt", listing.readAt().toString());
      ArrayNode tools = saved.putArray("tools");
      for (BridgeTools.Remote r : listing.tools()) tools.add(r.definition());
      ArrayNode gone = saved.putArray("gone");
      for (String g : listing.gone()) gone.add(g);
      byte[] bytes = Protocol.JSON.writeValueAsBytes(saved);
      if (bytes.length > MAX_SAVED_BYTES) {
        host.log().warn("The tools list is not kept for a restart: it is larger than " + (MAX_SAVED_BYTES >> 20) + " MB.");
        return;
      }
      Files.createDirectories(file.getParent());
      Path part = file.resolveSibling(file.getFileName() + ".part");
      Files.write(part, bytes);
      try {
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(part, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (NodeError | IOException | RuntimeException e) {
      host.log().warn("The tools list could not be kept for a restart: " + e.getMessage());
    }
  }

  // ---------------------------------------------------------------- calls

  /**
   * One call handed over by the endpoint: {@code {"tool": its name on the MCP server, "name": the name the agent
   * called, "arguments": {...}}}, already checked against the tool's input schema on the MCP server. The
   * message's payload is the arguments; its tags say which tool.
   */
  @Override
  public void serve(TriggerHost<Config> host, JsonNode request, Duration deadline, HeldCaller caller) {
    host.emitHeld("out", callMessage(host, request), deadline, caller);
  }

  static Message callMessage(TriggerHost<Config> host, JsonNode request) {
    JsonNode arguments = request.path("arguments");
    if (!arguments.isObject()) arguments = Protocol.NODES.objectNode();
    Set<String> tags = new LinkedHashSet<>();
    tags.add(TAG_TOOL + request.path("tool").asString(""));
    tags.add(TAG_NAME + request.path("name").asString(""));
    tags.add(TAG_SERVER + host.config().server().strip());
    Message m = host.newMessage(arguments);
    Set<String> all = new LinkedHashSet<>(m.tags());
    all.addAll(tags);
    return m.withTags(all);
  }

  /**
   * Simulate: one call typed in as {@code {"tool": "<name on the MCP server>", "arguments": {...}}}, checked
   * as an agent's would be against the last list read. The result the agent would get is written to
   * the node log.
   */
  @Override
  public void trigger(TriggerHost<Config> host, JsonNode payload) throws Exception {
    Config config = host.config();
    String tool = payload == null ? "" : payload.path("tool").asString("").strip();
    if (!config.ticked().contains(tool)) {
      throw new NodeError("Give the tool's name on the MCP server as \"tool\": one of the ticked tools ("
          + String.join(", ", config.ticked()) + "), and its arguments as \"arguments\".");
    }
    BridgeTools.Listing listing = BridgeTools.get(host.node().namespaceId(), host.node().id());
    BridgeTools.Remote remote = listing.find(tool);
    JsonNode arguments = payload.path("arguments").isObject() ? payload.get("arguments") : Protocol.NODES.objectNode();
    if (remote != null) {
      List<String> wrong = SchemaCheck.check(remote.definition().path("inputSchema"), arguments);
      if (!wrong.isEmpty()) {
        throw new NodeError("An agent's call with these arguments would be refused: " + String.join(" ", wrong));
      }
    }
    ObjectNode request = Protocol.NODES.objectNode();
    request.put("tool", tool);
    request.put("name", config.prefixStripped() + tool);
    request.set("arguments", arguments);
    Message message = callMessage(host, request);
    try {
      host.emitHeld("out", message, Duration.ofSeconds(config.waitSecondsOrDefault()), new LogCaller(host));
    } catch (UnsupportedOperationException e) {
      host.emit("out", message); // a host that holds no callers: the flow runs, no result shown
    }
  }

  /** The caller of a simulated call: says in the node log what the agent would have been sent. */
  private record LogCaller(TriggerHost<Config> host) implements HeldCaller {
    @Override
    public Answered answer(Message reply) {
      host.log().info("The agent would get: " + ToolResults.fromReply(reply, ToolResults.DEFAULT_ERROR_FLAG, true));
      return new Answered(200, -1);
    }

    @Override
    public Answered timedOut() {
      host.log().info("The agent would get: the tool did not answer in time (it waits "
          + host.config().waitSecondsOrDefault() + " s).");
      return new Answered(200, -1);
    }

    @Override
    public Answered gone(String why) {
      return new Answered(0, -1);
    }
  }

  // ---------------------------------------------------------------- the form

  /** The MCP server's tools for the tick list, read live; a tool that does not say it only reads is marked. */
  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if (!"tools".equals(source)) return List.of();
    List<Choice> choices = new ArrayList<>();
    for (McpClient.Tool t : McpCall.formTools(config.server(), form)) {
      if (choices.size() >= 1000) break;
      String label = changesThings(t.definition()) ? t.name() + " · changes things" : t.name();
      choices.add(new Choice(t.name(), label, McpCall.choiceWords(t.description())));
    }
    return choices;
  }

  /**
   * True unless the tool says it only reads ({@code annotations.readOnlyHint} true). The MCP
   * specification's default for a tool that says nothing is that it may change things, and may
   * destroy them.
   */
  static boolean changesThings(JsonNode definition) {
    JsonNode a = definition == null ? null : definition.get("annotations");
    boolean readOnly = a != null && a.path("readOnlyHint").isBoolean() && a.path("readOnlyHint").asBoolean();
    boolean destructive = a != null && a.path("destructiveHint").isBoolean() && a.path("destructiveHint").asBoolean();
    return destructive || !readOnly;
  }

  @Override
  public List<Problem> validate(Config config, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String prefix = config.prefixStripped();
    boolean prefixFits = PREFIX.matcher(prefix).matches();
    if (!prefixFits) {
      problems.add(Problem.error("prefix", "The name prefix is at most 64 letters, digits, '_', '-' or '.', such as broker_."));
    }
    if (config.ticked().isEmpty()) {
      problems.add(Problem.warning("tools", "No tool is ticked: the bridge offers nothing. Tick the MCP server's tools to offer."));
    }
    for (String name : prefixFits ? config.offered() : List.<String>of()) {
      if (!ToolSchemas.TOOL_NAME.matcher(name).matches()) {
        problems.add(Problem.error("tools", "'" + name + "' cannot be offered: a tool name is 1 to 128 letters, digits,"
            + " '_', '-' or '.'. Shorten the prefix, or untick the tool."));
      }
    }
    if (config.endpoint() != null && !config.endpoint().isBlank()) {
      for (String clash : EndpointNames.clashes(config.endpoint().strip(), config.offered(), draft)) {
        problems.add(Problem.error("tools", clash));
      }
    }
    if (config.waitSeconds() != null && config.waitSeconds() < 1) {
      problems.add(Problem.error("waitSeconds", "The wait time is at least 1 second."));
    } else if (config.waitSecondsOrDefault() > McpTool.MAX_WAIT_SECONDS) {
      problems.add(Problem.error("waitSeconds", "The wait time is at most " + McpTool.MAX_WAIT_SECONDS
          + " seconds: each call holds its memory while it waits."));
    } else if (config.waitSecondsOrDefault() > McpTool.LISTENER_WAIT_SECONDS) {
      problems.add(Problem.warning("waitSeconds", "The wait time is above " + McpTool.LISTENER_WAIT_SECONDS
          + " seconds, the flows listener's own wait (by default): the listener may answer the agent first."));
    }
    for (JsonNode call : draft.otherConfigs("mcp-call")) {
      if (!McpCall.FROM_MESSAGE.equals(call.path("toolFrom").asString(""))) continue;
      if (config.server() == null || !config.server().strip().equals(call.path("server").asString("").strip())) continue;
      int wait = call.path("waitSeconds").isNumber() ? call.get("waitSeconds").asInt() : McpCall.DEFAULT_WAIT_SECONDS;
      if (wait >= config.waitSecondsOrDefault()) {
        problems.add(Problem.warning("waitSeconds", "An MCP Call for the server '" + config.server().strip()
            + "' waits " + wait + " s, not less than this bridge's " + config.waitSecondsOrDefault()
            + " s: a slow call then ends with 'did not answer in time' while it may still run. Give the MCP Call"
            + " a shorter wait."));
        break;
      }
    }
    if (config.readMinutes() != null && (config.readMinutes() < 1 || config.readMinutes() > MAX_READ_MINUTES)) {
      problems.add(Problem.error("readMinutes", "Read the tools every 1 to " + MAX_READ_MINUTES + " minutes."));
    }
    if (!draft.replyConnected()) {
      problems.add(Problem.warning(null, "Nothing is connected to the reply connector: every call ends with 'the tool"
          + " did not answer in time' after " + config.waitSecondsOrDefault() + " s."));
    }
    return problems;
  }
}

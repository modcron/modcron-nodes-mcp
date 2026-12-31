// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Choice;
import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.FormView;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "mcp-call",
    name = "MCP Call",
    category = "ai",
    icon = "tool",
    simulateSafe = true, // simulating lists the server's tools (it reads) and never calls one
    description =
        "Calls a tool of another MCP server (an MCP server service) and passes on its result. The"
            + " tool is the one named here, or, after an MCP Bridge, the one the agent called"
            + " (Tool from: message). The arguments come from the message (by default the whole"
            + " payload) and are checked"
            + " against the tool's input schema before anything is sent. The result becomes the"
            + " payload: content (the tool's blocks), text (its text blocks joined) and, when the"
            + " tool gives one, structuredContent. A tool error leaves by the error output with the"
            + " tool's words, its payload marked isError: wired to a reply connector, the agent gets"
            + " the tool's own error. A call is sent once and never again, even when its answer is lost:"
            + " the error then says it may or may not have run. Simulate lists the server's tools"
            + " and checks the arguments, but never calls the tool: it shows the call a real run"
            + " would make. An answer is read up to 10 MB; a server with little working memory"
            + " refuses a smaller one.")
public class McpCall implements ProcessNode<McpCall.Config> {

  public record Config(
      @Field(
              label = "Server",
              kind = FieldKind.SERVICE,
              serviceType = "mcp-server",
              required = true,
              help = "The MCP server whose tool is called.")
          String server,
      @Field(
              label = "Tool from",
              kind = FieldKind.SELECT,
              options = {FIXED, FROM_MESSAGE},
              defaultValue = "\"" + FIXED + "\"",
              help =
                  "fixed: the tool named below. message: the tool an MCP Bridge was called for, as"
                      + " its message's tag mcp-tool:<name> says (the name on the remote server,"
                      + " without the bridge's prefix); the bridge's server must be the one chosen"
                      + " here.")
          String toolFrom,
      @Field(
              label = "Tool",
              kind = FieldKind.SELECT,
              showWhen = "toolFrom=" + FIXED + "|",
              optionsFrom = "tools",
              optionsDependOn = {"server"},
              help =
                  "The tool's name, as the server lists it: chosen from the list read from the"
                      + " server, or typed when the server cannot be reached from the form.")
          String tool,
      @Field(
              label = "Arguments",
              kind = FieldKind.PATH,
              defaultValue = "\"payload\"",
              help =
                  "Where in the message the arguments are: a JSON object of the tool's inputs, such"
                      + " as payload or payload.query. Nothing there: no arguments.")
          String arguments,
      @Field(
              label = "Wait time (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "60",
              newNodeValue = "" + NEW_NODE_WAIT_SECONDS,
              help =
                  "How long to wait for the tool's result, 1 to 600 seconds. With no result by"
                      + " then the message leaves by the error output, saying the tool may or may"
                      + " not have run. Behind an MCP Bridge or an MCP Tool, wait less than they do"
                      + " (30 s by default), so the agent hears these words in time.")
          Integer waitSeconds) {

    int waitOrDefault() {
      return waitSeconds == null ? DEFAULT_WAIT_SECONDS : waitSeconds;
    }

    String argumentsOrDefault() {
      return arguments == null || arguments.isBlank() ? "payload" : arguments.strip();
    }

    boolean fromMessage() {
      return FROM_MESSAGE.equals(toolFrom == null ? "" : toolFrom.strip());
    }
  }

  static final String FIXED = "fixed";
  static final String FROM_MESSAGE = "message";

  /** The wait of a node saved without one: what it has always been. */
  static final int DEFAULT_WAIT_SECONDS = 60;

  /**
   * The wait a new node is given: shorter than the reply wait of an MCP Bridge or MCP Tool before
   * it (30 s by default, the flows listener's own), so a slow call's words reach the agent before
   * the agent is told the tool did not answer.
   */
  static final int NEW_NODE_WAIT_SECONDS = 25;
  static final int MAX_WAIT_SECONDS = 600;

  /** How long a server's revision is kept once found out. */
  static final long ERA_KEEP_MILLIS = 10 * 60_000;

  /** At most this much of a tool error's text goes into the error words. */
  static final int ERROR_WORDS = 1000;

  private record Kept<T>(T value, long until) {}

  private final Map<String, Kept<McpClient.Era>> eras = new ConcurrentHashMap<>();
  private final Map<String, Kept<McpClient.Tools>> tools = new ConcurrentHashMap<>();
  private final LongSupplier millis = System::currentTimeMillis;

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) throws Exception {
    try {
      return call(in, host);
    } catch (com.modcron.node.NeedsSigningIn e) {
      throw ServiceSignIn.wayOut(e); // what to do first, said once, for the service or its token
    }
  }

  private Outputs call(Message in, NodeHost<Config> host) throws Exception {
    Config config = host.config();
    String name = config.fromMessage() ? toolFromMessage(in, config) : config.tool() == null ? "" : config.tool().strip();
    JsonNode arguments = in.valueAt(config.argumentsOrDefault());
    if (arguments == null || arguments.isNull() || arguments.isMissingNode()) {
      arguments = Protocol.NODES.objectNode();
    }
    if (!arguments.isObject()) {
      throw new NodeError(
          "The arguments at " + config.argumentsOrDefault() + " must be a JSON object of the tool's inputs.");
    }
    RemoteServer server = host.service(config.server(), RemoteServer.class);
    if (server == null) throw new NodeError("There is no MCP server service called '" + config.server() + "'.");
    if (host.simulating()) return simulate(in, host, server, name, arguments);
    try (McpClient client = client(host, config.server(), server)) {
      McpClient.Era era = era(server, client);
      McpClient.Tool tool = tool(server, client, era, name);
      List<String> wrong = SchemaCheck.check(tool.inputSchema(), arguments);
      if (!wrong.isEmpty()) {
        throw new NodeError("The tool '" + name + "' was not called: " + String.join(" ", wrong));
      }
      JsonNode result;
      try {
        result = client.call(era, tool, arguments, Duration.ofSeconds(config.waitOrDefault()));
      } catch (McpClient.ServerError e) {
        if (e.code == Protocol.INVALID_PARAMS) tools.remove(key(server)); // its list may have changed
        throw e;
      }
      ObjectNode payload = Protocol.NODES.objectNode();
      JsonNode content = result.path("content");
      payload.set("content", content.isArray() ? content : Protocol.NODES.arrayNode());
      payload.put("text", text(content));
      if (result.has("structuredContent")) payload.set("structuredContent", result.get("structuredContent"));
      boolean toolError = result.path("isError").asBoolean(false);
      if (toolError) payload.put("isError", true); // wired to a reply connector, it stays a tool error
      Message out = in.withPayload(payload);
      if (toolError) {
        String words = text(content);
        if (words.length() > ERROR_WORDS) words = cut(words, ERROR_WORDS) + "…";
        return Outputs.error(out, "The tool '" + name + "' answered with an error: " + (words.isBlank() ? "(no words)" : words));
      }
      return Outputs.to("out", out);
    }
  }

  /**
   * Simulate: the tool is looked up and the arguments checked as a real run does (listing tools
   * changes nothing), but the tool is never called. The payload shows the call a real run would
   * make; a listing that fails is said in words and nothing more is done.
   */
  private Outputs simulate(Message in, NodeHost<Config> host, RemoteServer server, String name, JsonNode arguments)
      throws NodeError {
    ObjectNode shown = Protocol.NODES.objectNode();
    shown.put("simulated", true);
    shown.put("server", server.url());
    shown.put("tool", name);
    shown.set("arguments", arguments);
    McpClient.Tool tool;
    try (McpClient client = client(host, host.config().server(), server)) {
      McpClient.Era era = era(server, client);
      tool = tool(server, client, era, name);
    } catch (McpClient.NoSuchTool e) {
      throw e; // a real run stops here too
    } catch (NodeError e) {
      shown.put("checked", false);
      shown.put("note", "The tools could not be listed, so the arguments were not checked: " + e.getMessage()
          + " Simulate never calls the tool.");
      return Outputs.to("out", in.withPayload(shown));
    }
    List<String> wrong = SchemaCheck.check(tool.inputSchema(), arguments);
    if (!wrong.isEmpty()) {
      throw new NodeError("The tool '" + name + "' would not be called: " + String.join(" ", wrong));
    }
    shown.put("checked", true);
    shown.put("note", "The arguments fit the tool's input schema. Simulate never calls the tool: a real run calls"
        + " it once with these arguments.");
    return Outputs.to("out", in.withPayload(shown));
  }

  /**
   * The tool an MCP Bridge was called for: its message's one {@code mcp-tool:} tag. Refused in words
   * when there is none, more than one, or the bridge's server is not this node's.
   */
  static String toolFromMessage(Message in, Config config) throws NodeError {
    String tool = null;
    String server = null;
    for (String tag : in.tags()) {
      if (tag.startsWith(McpBridge.TAG_TOOL)) {
        if (tool != null) {
          throw new NodeError("The message names more than one tool (tags mcp-tool:…): it should come from one MCP Bridge.");
        }
        tool = tag.substring(McpBridge.TAG_TOOL.length()).strip();
      } else if (tag.startsWith(McpBridge.TAG_SERVER)) {
        server = tag.substring(McpBridge.TAG_SERVER.length()).strip();
      }
    }
    if (tool == null || tool.isEmpty()) {
      throw new NodeError("The message names no tool: the tool comes from the message (tag mcp-tool:<name>),"
          + " which an MCP Bridge adds. Wire this node after an MCP Bridge, or choose a fixed tool.");
    }
    String mine = config.server() == null ? "" : config.server().strip();
    if (server != null && !server.equals(mine)) {
      throw new NodeError("The tool '" + tool + "' was not called: the MCP Bridge took it from the MCP server '"
          + server + "', and this node calls '" + mine + "'.");
    }
    return tool;
  }

  static String text(JsonNode content) {
    StringBuilder b = new StringBuilder();
    for (JsonNode block : content) {
      if ("text".equals(block.path("type").asString("")) && block.path("text").isString()) {
        if (!b.isEmpty()) b.append('\n');
        b.append(block.get("text").stringValue());
      }
    }
    return b.toString();
  }

  private static String key(RemoteServer server) {
    return server.url().strip() + " " + server.protocolOrDefault();
  }

  private McpClient.Era era(RemoteServer server, McpClient client) throws NodeError {
    long now = millis.getAsLong();
    Kept<McpClient.Era> k = eras.get(key(server));
    if (k != null && k.until() > now) return k.value();
    McpClient.Era era = client.era();
    eras.put(key(server), new Kept<>(era, now + ERA_KEEP_MILLIS));
    return era;
  }

  private McpClient.Tool tool(RemoteServer server, McpClient client, McpClient.Era era, String name) throws NodeError {
    long now = millis.getAsLong();
    Kept<McpClient.Tools> k = tools.get(key(server));
    McpClient.Tools list = k != null && k.until() > now ? k.value() : null;
    if (list == null || list.find(name) == null) { // not kept, or a tool new since
      list = client.tools(era);
      tools.put(key(server), new Kept<>(list, now + list.keepMillis()));
    }
    McpClient.Tool tool = list.find(name);
    if (tool == null) {
      List<String> names = list.names();
      throw new McpClient.NoSuchTool(
          "The MCP server has no tool '" + name + "'"
              + (names.isEmpty() ? " (it lists none)." : " (its tools: " + String.join(", ", names.subList(0, Math.min(20, names.size()))) + ")."));
    }
    return tool;
  }

  private static McpClient client(NodeHost<?> host, String serviceName, RemoteServer server) throws NodeError {
    return McpClient.forNode(host, serviceName, server);
  }

  /** The tools for the form: read from the server live. */
  @Override
  public List<Choice> options(String source, Config config, FormView form) throws NodeError {
    if (!"tools".equals(source)) return List.of();
    List<Choice> choices = new ArrayList<>();
    for (McpClient.Tool t : formTools(config.server(), form)) {
      if (choices.size() >= 1000) break;
      choices.add(new Choice(t.name(), t.name(), choiceWords(t.description())));
    }
    return choices;
  }

  /** At most this many characters of a tool's description go with its choice in a form. */
  static final int CHOICE_WORDS = 300;

  /**
   * A tool's description for its choice in a form: cut at {@link #CHOICE_WORDS}, since the form
   * refuses a whole list past its size limit, and a server with many long descriptions could then
   * not be chosen from at all. Null when there is none.
   */
  static String choiceWords(String description) {
    if (description == null || description.isBlank()) return null;
    String d = description.strip();
    return d.length() <= CHOICE_WORDS ? d : cut(d, CHOICE_WORDS - 1) + "…";
  }

  /**
   * The first {@code n} characters of a text, one fewer when the cut would split a pair of
   * surrogates (an emoji, say): half of one is not text.
   */
  static String cut(String text, int n) {
    if (n <= 0) return "";
    if (text.length() <= n) return text;
    return Character.isHighSurrogate(text.charAt(n - 1)) ? text.substring(0, n - 1) : text.substring(0, n);
  }

  /** A service's tools, read live for a form: one try, a short wait. */
  static List<McpClient.Tool> formTools(String serviceName, FormView form) throws NodeError {
    if (serviceName == null || serviceName.isBlank()) {
      throw new NodeError("Choose the MCP server first.");
    }
    RemoteServer server = form.service(serviceName, RemoteServer.class);
    if (server == null) {
      // a form gets no service that needs signing in, as it gets none that does not exist
      throw new NodeError(
          "Check the MCP server service '" + serviceName + "' in Settings › Services: it must exist"
              + " and, if it signs in, be signed in. The form cannot read it now.");
    }
    try (McpClient client = McpClient.forForm(form, serviceName, server)) {
      return client.tools(client.era()).tools();
    }
  }

  @Override
  public List<Problem> validate(Config config, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    // (the server is a required service field: the server says "Choose … service." once)
    if (config.toolFrom() != null && !config.toolFrom().isBlank()
        && !FIXED.equals(config.toolFrom().strip()) && !config.fromMessage()) {
      problems.add(Problem.error("toolFrom", "Tool from is fixed or message."));
    }
    if (!config.fromMessage() && (config.tool() == null || config.tool().isBlank())) {
      problems.add(Problem.error("tool", "Choose or type the tool's name."));
    }
    if (config.arguments() != null && !config.arguments().isBlank() && !Path.isValid(config.arguments().strip())) {
      problems.add(Problem.error("arguments", "The arguments are a path such as payload or payload.query."));
    }
    if (config.waitSeconds() != null && (config.waitSeconds() < 1 || config.waitSeconds() > MAX_WAIT_SECONDS)) {
      problems.add(Problem.error("waitSeconds", "The wait time is 1 to " + MAX_WAIT_SECONDS + " seconds."));
    }
    return problems;
  }
}

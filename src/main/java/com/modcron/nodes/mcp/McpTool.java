// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.HeldCaller;
import com.modcron.node.Message;
import com.modcron.node.NodeError;
import com.modcron.node.NodeType;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.Served;
import com.modcron.node.TriggerHost;
import com.modcron.node.TriggerNode;
import com.modcron.node.Triggerable;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import tools.jackson.databind.JsonNode;

@NodeType(
    id = "mcp-tool",
    name = "MCP Tool",
    category = "ai",
    icon = "tool",
    takesOutsideInput = true,
    replyConnector = true,
    description =
        "One tool that AI agents can call on an MCP endpoint. Each call is one message, with the"
            + " agent's arguments as the payload; the message that reaches this node's reply"
            + " connector is the tool's result, sent to the agent as it is: a text payload as text,"
            + " any other payload as its JSON (and, for an object, as structured content too), a"
            + " payload that already is a tool result ({\"content\": [...]}) unchanged. A reply"
            + " whose error flag (payload.isError) is true is a tool error. Wire error outputs"
            + " through MCP Error to the reply connector so the agent hears about failures in"
            + " words. No reply within the wait time: the agent is told the tool did not answer in"
            + " time. The arguments are checked against the inputs before the flow sees them. A"
            + " disabled tool leaves the agents' list.")
public class McpTool
    implements TriggerNode<McpTool.Config>, Triggerable<McpTool.Config>, Served<McpTool.Config> {

  /** One named input of a tool. */
  public record Input(
      @Field(label = "Name", required = true, help = "The argument's name, such as city.") String name,
      @Field(
              label = "Type",
              kind = FieldKind.SELECT,
              options = {"string", "number", "integer", "boolean", "object", "array"},
              defaultValue = "\"string\"",
              help = "The JSON type the argument must have.")
          String type,
      @Field(
              label = "Required",
              kind = FieldKind.BOOLEAN,
              defaultValue = "false",
              help = "A call without this argument is refused.")
          Boolean required,
      @Field(
              label = "Description",
              help = "What the agent should give here, such as 'The city, in English'.")
          String description) {}

  public record Config(
      @Field(
              label = "Endpoint",
              kind = FieldKind.SERVICE,
              serviceType = "mcp-endpoint",
              required = true,
              help = "The MCP endpoint this tool is offered on.")
          String endpoint,
      @Field(
              label = "Tool name",
              required = true,
              help =
                  "The name agents call the tool by, such as get_weather: 1 to 128 letters,"
                      + " digits, '_', '-' or '.', unique on its endpoint.")
          String name,
      @Field(
              label = "Description",
              kind = FieldKind.MULTILINE,
              help =
                  "What the tool does and when to use it, for the AI model: it decides from this"
                      + " whether and how to call the tool.")
          String description,
      @Field(
              label = "Inputs",
              kind = FieldKind.ROWS,
              help = "The arguments the tool takes. A call with a missing required input, an input"
                  + " of the wrong type or an input not listed is refused in words the agent can"
                  + " act on; the flow does not see it.")
          List<Input> inputs,
      @Field(
              label = "Wait time (seconds)",
              kind = FieldKind.NUMBER,
              defaultValue = "30",
              help =
                  "How long the agent waits for the reply, 1 to 300 seconds. With no reply by"
                      + " then it is told the tool did not answer in time. Above the flows"
                      + " listener's own wait (30 s by default) the listener answers first.")
          Integer waitSeconds,
      @Field(
              label = "Error flag",
              kind = FieldKind.PATH,
              defaultValue = "\"" + ToolResults.DEFAULT_ERROR_FLAG + "\"",
              help =
                  "Where in the reply a true value marks it as a tool error. MCP Error sets"
                      + " payload.isError.")
          String errorFlag) {

    int waitSecondsOrDefault() {
      return waitSeconds == null ? DEFAULT_WAIT_SECONDS : waitSeconds;
    }

    String nameStripped() {
      return name == null ? "" : name.strip();
    }

    List<Input> inputsOrNone() {
      return inputs == null ? List.of() : inputs;
    }
  }

  static final int DEFAULT_WAIT_SECONDS = 30;

  /** The flows listener's own wait for an answer, by default (a server setting). */
  static final int LISTENER_WAIT_SECONDS = 30;

  /**
   * The longest wait taken: a call's working memory is held for the whole wait, so it is bounded
   * (a listener set to wait longer is a server setting; few go past this).
   */
  static final int MAX_WAIT_SECONDS = 300;

  @Override
  public void start(TriggerHost<Config> host) {
    // Calls come from the endpoint, which hands each to this node (Served's default: the arguments
    // emitted held on 'out'); the node holds no listener.
  }

  /**
   * Simulate: one call with the arguments typed in, checked as an agent's would be. The result the
   * agent would get is written to the node log.
   */
  @Override
  public void trigger(TriggerHost<Config> host, JsonNode payload) throws Exception {
    Config config = host.config();
    JsonNode arguments = payload == null ? Protocol.NODES.objectNode() : payload;
    List<String> wrong = ToolSchemas.check(config.inputsOrNone(), arguments);
    if (!wrong.isEmpty()) {
      throw new NodeError("An agent's call with these arguments would be refused: " + String.join(" ", wrong));
    }
    Message request = host.newMessage(arguments);
    try {
      host.emitHeld(
          "out",
          request,
          Duration.ofSeconds(config.waitSecondsOrDefault()),
          new LogCaller(host, config));
    } catch (UnsupportedOperationException e) {
      host.emit("out", request); // a host that holds no callers: the flow runs, no result shown
    }
  }

  /** The caller of a simulated call: says in the node log what the agent would have been sent. */
  private record LogCaller(TriggerHost<Config> host, Config config) implements HeldCaller {
    @Override
    public Answered answer(Message reply) {
      JsonNode result = ToolResults.fromReply(reply, config.errorFlag());
      host.log().info("The agent would get: " + result);
      return new Answered(200, -1);
    }

    @Override
    public Answered timedOut() {
      host.log().info("The agent would get: " + ToolCaller.timedOutWords(config));
      return new Answered(200, -1);
    }

    @Override
    public Answered gone(String why) {
      return new Answered(0, -1);
    }
  }

  @Override
  public List<Problem> validate(Config config, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    // (the endpoint is a required service field: the server says "Choose … service." once)
    String name = config.nameStripped();
    if (name.isEmpty()) {
      problems.add(Problem.error("name", "A tool name is required."));
    } else if (!ToolSchemas.TOOL_NAME.matcher(name).matches()) {
      problems.add(
          Problem.error(
              "name",
              "A tool name is 1 to 128 letters, digits, '_', '-' or '.' (no spaces), such as"
                  + " get_weather."));
    } else if (config.endpoint() != null) {
      // the other tools on the same endpoint service, across namespaces for a server service; an
      // older host gives none, so the namespace's own are checked too
      boolean taken = false;
      for (JsonNode other : draft.serviceMembers()) {
        taken |= name.equals(other.path("name").asString("").strip());
      }
      for (JsonNode other : draft.otherConfigs("mcp-tool")) {
        taken |= config.endpoint().strip().equals(other.path("endpoint").asString("").strip())
            && name.equals(other.path("name").asString("").strip());
      }
      if (taken) {
        problems.add(
            Problem.error(
                "name",
                "A tool named '"
                    + name
                    + "' already exists on the endpoint '"
                    + config.endpoint().strip()
                    + "': tool names are unique on an endpoint."));
      }
      if (!taken) {
        // an MCP Bridge's remote tools: a member's shown offers, or a bridge's config in this namespace
        for (String clash : EndpointNames.bridgeClashes(config.endpoint().strip(), name, draft)) {
          problems.add(Problem.error("name", clash));
        }
      }
    }
    if (config.description() == null || config.description().isBlank()) {
      problems.add(
          Problem.warning(
              "description",
              "No description: the AI model decides from it whether and how to call the tool."));
    }
    Set<String> seen = new HashSet<>();
    for (Input input : config.inputsOrNone()) {
      String n = input == null || input.name() == null ? "" : input.name().strip();
      if (n.isEmpty()) {
        problems.add(Problem.error("inputs", "Every input needs a name."));
      } else if (!ToolSchemas.INPUT_NAME.matcher(n).matches()) {
        problems.add(
            Problem.error(
                "inputs",
                "The input name '"
                    + n
                    + "' is not usable: start with a letter or '_', then letters, digits, '_', '-'"
                    + " or '.', at most 64."));
      } else if (!seen.add(n)) {
        problems.add(Problem.error("inputs", "Two inputs are called '" + n + "'."));
      }
      if (input != null
          && input.type() != null
          && !input.type().isBlank()
          && !ToolSchemas.TYPES.contains(input.type().strip())) {
        problems.add(
            Problem.error(
                "inputs",
                "The input '" + n + "' has the type '" + input.type() + "'; choose one of "
                    + String.join(", ", ToolSchemas.TYPES) + "."));
      }
    }
    if (config.waitSeconds() != null && config.waitSeconds() < 1) {
      problems.add(Problem.error("waitSeconds", "The wait time is at least 1 second."));
    } else if (config.waitSecondsOrDefault() > MAX_WAIT_SECONDS) {
      problems.add(
          Problem.error(
              "waitSeconds",
              "The wait time is at most "
                  + MAX_WAIT_SECONDS
                  + " seconds: each call holds its memory while it waits. For longer work, answer"
                  + " at once and let the agent ask again later."));
    } else if (config.waitSecondsOrDefault() > LISTENER_WAIT_SECONDS) {
      problems.add(
          Problem.warning(
              "waitSeconds",
              "The wait time is above "
                  + LISTENER_WAIT_SECONDS
                  + " seconds, the flows listener's own wait (by default): the listener may answer"
                  + " the agent first, so the longer wait may never take effect."));
    }
    if (config.errorFlag() != null && !config.errorFlag().isBlank() && !Path.isValid(config.errorFlag().strip())) {
      problems.add(
          Problem.error("errorFlag", "The error flag is a path such as payload.isError."));
    }
    if (!draft.replyConnected()) {
      problems.add(
          Problem.warning(
              null,
              "Nothing is connected to the reply connector: every call ends with 'the tool did"
                  + " not answer in time' after "
                  + config.waitSecondsOrDefault()
                  + " s."));
    }
    return problems;
  }
}

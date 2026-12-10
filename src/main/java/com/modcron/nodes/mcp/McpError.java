// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.DraftView;
import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.Message;
import com.modcron.node.NodeHost;
import com.modcron.node.NodeType;
import com.modcron.node.Outputs;
import com.modcron.node.Path;
import com.modcron.node.Problem;
import com.modcron.node.ProcessNode;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@NodeType(
    id = "mcp-error",
    name = "MCP Error",
    category = "general",
    icon = "alert-triangle",
    simulateSafe = true,
    description =
        "Turns a failed message into a tool error for the agent. Wire the error outputs of a"
            + " tool's flow into it, and its output to the MCP Tool's reply connector: the agent"
            + " then reads what went wrong, in words, and can correct its call. The text comes from"
            + " the template (by default the failing node's name and its error words); the payload"
            + " becomes a tool result with the error flag (payload.isError) set.")
public class McpError implements ProcessNode<McpError.Config> {

  public record Config(
      @Field(
              label = "Text",
              kind = FieldKind.MULTILINE,
              templates = true,
              defaultValue = "\"" + McpError.DEFAULT_TEMPLATE + "\"",
              help =
                  "What the agent reads. May use {{path}}, such as {{error.nodeName}} (the node that"
                      + " failed), {{error.what}} (its error words) or {{payload.city}}. Keep"
                      + " secrets out of it: the agent sees it all. Name small values: a whole"
                      + " large payload ({{payload}}) is built into the text in full.")
          String text) {}

  static final String DEFAULT_TEMPLATE = "{{error.nodeName}} failed: {{error.what}}";

  /** The text when the template gives nothing, such as a message with no error record. */
  static final String FALLBACK = "The tool failed.";

  private static final Pattern TEMPLATE = Pattern.compile("\\{\\{\\s*([^}]*?)\\s*}}");

  @Override
  public Outputs onMessage(Message in, NodeHost<Config> host) {
    String template = host.config().text();
    String text = render(template == null || template.isBlank() ? DEFAULT_TEMPLATE : template, in).strip();
    if (text.isEmpty() || text.equals("failed:")) {
      text = FALLBACK;
    }
    ObjectNode payload = Protocol.toolError(text);
    return Outputs.to("out", in.withPayload(payload));
  }

  /** The template with each {{path}} replaced by the value there: text as it is, other values as JSON, nothing for none. */
  static String render(String template, Message message) {
    Matcher m = TEMPLATE.matcher(template);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String path = m.group(1);
      String value = "";
      if (Path.isValid(path)) {
        JsonNode v = Path.parse(path).read(message);
        if (v != null && !v.isNull() && !v.isMissingNode()) {
          value = v.isString() ? v.stringValue() : v.toString();
        }
      }
      m.appendReplacement(out, Matcher.quoteReplacement(value));
    }
    m.appendTail(out);
    return out.toString();
  }

  @Override
  public List<Problem> validate(Config config, DraftView draft) {
    List<Problem> problems = new ArrayList<>();
    String template = config.text();
    if (template != null) {
      Matcher m = TEMPLATE.matcher(template);
      while (m.find()) {
        if (!Path.isValid(m.group(1))) {
          problems.add(
              Problem.error("text", "'{{" + m.group(1) + "}}' is not a path, such as {{error.what}}."));
        }
      }
    }
    if (!draft.outputWired("out")) {
      problems.add(
          Problem.warning(
              null, "The output goes nowhere: wire it to the MCP Tool's reply connector."));
    }
    return problems;
  }
}

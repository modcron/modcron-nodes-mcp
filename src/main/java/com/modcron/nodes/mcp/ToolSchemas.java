// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** A tool's inputs as the JSON Schema agents read, and the check of a call's arguments against them. */
final class ToolSchemas {
  private ToolSchemas() {}

  /** The input types offered: JSON Schema's own type names. */
  static final List<String> TYPES = List.of("string", "number", "integer", "boolean", "object", "array");

  /** Tool names, as the specification advises: 1 to 128 of these characters. */
  static final Pattern TOOL_NAME = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

  /** Input names: what a model can type as a JSON property name without surprises. */
  static final Pattern INPUT_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_.-]{0,63}");

  static String typeOf(McpTool.Input input) {
    return input.type() == null || input.type().isBlank() ? "string" : input.type().strip();
  }

  /** The tool's {@code inputSchema}: an object with one property per input; nothing else allowed. */
  static ObjectNode inputSchema(List<McpTool.Input> inputs) {
    ObjectNode schema = Protocol.NODES.objectNode();
    schema.put("type", "object");
    ObjectNode properties = schema.putObject("properties");
    ArrayNode required = Protocol.NODES.arrayNode();
    for (McpTool.Input input : inputs == null ? List.<McpTool.Input>of() : inputs) {
      if (input == null || input.name() == null || input.name().isBlank()) continue;
      ObjectNode p = properties.putObject(input.name().strip());
      p.put("type", typeOf(input));
      if (input.description() != null && !input.description().isBlank()) {
        p.put("description", input.description().strip());
      }
      if (Boolean.TRUE.equals(input.required())) {
        required.add(input.name().strip());
      }
    }
    if (!required.isEmpty()) {
      schema.set("required", required);
    }
    schema.put("additionalProperties", false);
    return schema;
  }

  /**
   * What is wrong with a call's arguments, in words for the model to correct its call; empty if
   * nothing. Checks the arguments are an object, every required input is there, each given input
   * has its type, and there is nothing else.
   */
  static List<String> check(List<McpTool.Input> inputs, JsonNode arguments) {
    List<String> wrong = new ArrayList<>();
    if (arguments == null || arguments.isNull() || arguments.isMissingNode()) {
      arguments = Protocol.NODES.objectNode();
    }
    if (!arguments.isObject()) {
      wrong.add("The arguments must be a JSON object of named inputs.");
      return wrong;
    }
    Set<String> known = new HashSet<>();
    for (McpTool.Input input : inputs == null ? List.<McpTool.Input>of() : inputs) {
      if (input == null || input.name() == null || input.name().isBlank()) continue;
      String name = input.name().strip();
      known.add(name);
      JsonNode value = arguments.get(name);
      if (value == null || value.isNull()) {
        if (Boolean.TRUE.equals(input.required())) {
          wrong.add("'" + name + "' is required (" + article(typeOf(input)) + ").");
        }
        continue;
      }
      if (!hasType(value, typeOf(input))) {
        wrong.add(
            "'" + name + "' must be " + article(typeOf(input)) + ", not " + describe(value) + ".");
      }
    }
    for (String name : arguments.propertyNames()) {
      if (!known.contains(name)) {
        wrong.add(
            "'"
                + name
                + "' is not an input of this tool"
                + (known.isEmpty() ? " (it takes none)." : " (its inputs: " + String.join(", ", sorted(known)) + ")."));
      }
    }
    return wrong;
  }

  static boolean hasType(JsonNode value, String type) {
    return switch (type) {
      case "string" -> value.isString();
      case "number" -> value.isNumber();
      case "integer" -> value.isIntegralNumber() || (value.isNumber() && isWhole(value));
      case "boolean" -> value.isBoolean();
      case "object" -> value.isObject();
      case "array" -> value.isArray();
      default -> true;
    };
  }

  private static boolean isWhole(JsonNode number) {
    try {
      BigDecimal d = number.decimalValue();
      return d.signum() == 0 || d.stripTrailingZeros().scale() <= 0;
    } catch (RuntimeException e) {
      return false;
    }
  }

  private static String article(String type) {
    return switch (type) {
      case "integer", "object", "array" -> "an " + type;
      default -> "a " + type;
    };
  }

  private static String describe(JsonNode value) {
    if (value.isString()) return "a string";
    if (value.isIntegralNumber()) return "an integer";
    if (value.isNumber()) return "a number";
    if (value.isBoolean()) return "a boolean";
    if (value.isArray()) return "an array";
    if (value.isObject()) return "an object";
    return "null";
  }

  private static List<String> sorted(Set<String> names) {
    List<String> list = new ArrayList<>(names);
    list.sort(null);
    return list;
  }
}

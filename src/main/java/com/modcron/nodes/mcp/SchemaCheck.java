// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import tools.jackson.databind.JsonNode;

/**
 * Arguments checked against a tool's input schema before they are sent, so a wrong call is told in
 * words without reaching the server. The keywords most tool schemas use are checked: type,
 * required, properties, additionalProperties, items, enum, const, minimum, maximum,
 * exclusiveMinimum, exclusiveMaximum, minLength, maxLength, minItems and maxItems. Any other
 * keyword ($ref, oneOf, pattern, format, ...) is left to the server, which checks its own inputs.
 */
final class SchemaCheck {
  private SchemaCheck() {}

  /** How deep the schema and value are followed; deeper parts are left to the server. */
  static final int MAX_DEPTH = 32;

  /** At most this many problems are told. */
  static final int MAX_PROBLEMS = 10;

  static List<String> check(JsonNode schema, JsonNode value) {
    List<String> problems = new ArrayList<>();
    check(schema, value, "arguments", 0, problems);
    return problems;
  }

  private static void check(JsonNode schema, JsonNode value, String at, int depth, List<String> problems) {
    if (schema == null || !schema.isObject() || depth > MAX_DEPTH || problems.size() >= MAX_PROBLEMS) return;
    JsonNode type = schema.get("type");
    if (type != null && !typeMatches(type, value)) {
      problems.add(at + " must be " + typeWords(type) + ", not " + describe(value) + ".");
      return;
    }
    JsonNode en = schema.get("enum");
    if (en != null && en.isArray()) {
      boolean found = false;
      for (JsonNode option : en) found |= same(option, value);
      if (!found) problems.add(at + " must be one of " + en + ", not " + value + ".");
    }
    JsonNode cn = schema.get("const");
    if (cn != null && !same(cn, value)) problems.add(at + " must be " + cn + ", not " + value + ".");
    if (value.isNumber()) numbers(schema, value, at, problems);
    if (value.isString()) {
      int length = value.stringValue().codePointCount(0, value.stringValue().length());
      if (schema.path("minLength").isNumber() && length < schema.get("minLength").asLong()) {
        problems.add(at + " must be at least " + schema.get("minLength").asLong() + " characters long.");
      }
      if (schema.path("maxLength").isNumber() && length > schema.get("maxLength").asLong()) {
        problems.add(at + " must be at most " + schema.get("maxLength").asLong() + " characters long.");
      }
    }
    if (value.isArray()) {
      if (schema.path("minItems").isNumber() && value.size() < schema.get("minItems").asLong()) {
        problems.add(at + " must have at least " + schema.get("minItems").asLong() + " items.");
      }
      if (schema.path("maxItems").isNumber() && value.size() > schema.get("maxItems").asLong()) {
        problems.add(at + " must have at most " + schema.get("maxItems").asLong() + " items.");
      }
      JsonNode items = schema.get("items");
      if (items != null && items.isObject()) {
        for (int i = 0; i < value.size(); i++) check(items, value.get(i), at + "[" + i + "]", depth + 1, problems);
      }
    }
    if (value.isObject()) {
      JsonNode required = schema.get("required");
      if (required != null && required.isArray()) {
        for (JsonNode r : required) {
          if (r.isString() && (!value.has(r.stringValue()))) {
            problems.add(at + "." + r.stringValue() + " is required.");
          }
        }
      }
      JsonNode properties = schema.path("properties");
      JsonNode additional = schema.get("additionalProperties");
      for (Map.Entry<String, JsonNode> field : value.properties()) {
        JsonNode property = properties.get(field.getKey());
        if (property != null) {
          check(property, field.getValue(), at + "." + field.getKey(), depth + 1, problems);
        } else if (additional != null && additional.isBoolean() && !additional.asBoolean()) {
          List<String> names = new ArrayList<>(properties.propertyNames());
          names.sort(null);
          problems.add(
              at + "." + field.getKey() + " is not an input of this tool"
                  + (names.isEmpty() ? " (it takes none)." : " (its inputs: " + String.join(", ", names) + ")."));
        } else if (additional != null && additional.isObject()) {
          check(additional, field.getValue(), at + "." + field.getKey(), depth + 1, problems);
        }
      }
    }
  }

  private static void numbers(JsonNode schema, JsonNode value, String at, List<String> problems) {
    BigDecimal v = value.decimalValue();
    if (schema.path("minimum").isNumber() && v.compareTo(schema.get("minimum").decimalValue()) < 0) {
      problems.add(at + " must be at least " + schema.get("minimum") + ".");
    }
    if (schema.path("maximum").isNumber() && v.compareTo(schema.get("maximum").decimalValue()) > 0) {
      problems.add(at + " must be at most " + schema.get("maximum") + ".");
    }
    if (schema.path("exclusiveMinimum").isNumber() && v.compareTo(schema.get("exclusiveMinimum").decimalValue()) <= 0) {
      problems.add(at + " must be more than " + schema.get("exclusiveMinimum") + ".");
    }
    if (schema.path("exclusiveMaximum").isNumber() && v.compareTo(schema.get("exclusiveMaximum").decimalValue()) >= 0) {
      problems.add(at + " must be less than " + schema.get("exclusiveMaximum") + ".");
    }
  }

  private static boolean typeMatches(JsonNode type, JsonNode value) {
    if (type.isArray()) {
      for (JsonNode t : type) if (t.isString() && one(t.stringValue(), value)) return true;
      return false;
    }
    return !type.isString() || one(type.stringValue(), value);
  }

  private static boolean one(String type, JsonNode value) {
    return switch (type) {
      case "null" -> value.isNull();
      case "integer" -> ToolSchemas.hasType(value, "integer");
      case "string", "number", "boolean", "object", "array" -> ToolSchemas.hasType(value, type);
      default -> true;
    };
  }

  private static boolean same(JsonNode a, JsonNode b) {
    if (a.isNumber() && b.isNumber()) return a.decimalValue().compareTo(b.decimalValue()) == 0;
    return a.equals(b);
  }

  private static String typeWords(JsonNode type) {
    if (type.isArray()) {
      List<String> names = new ArrayList<>();
      for (JsonNode t : type) names.add(t.asString(""));
      return "one of " + String.join(", ", names);
    }
    String t = type.asString("");
    return switch (t) {
      case "integer", "object", "array" -> "an " + t;
      case "null" -> "null";
      default -> "a " + t;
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
}

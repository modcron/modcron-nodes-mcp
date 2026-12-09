// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;

/**
 * What a JSON text costs on the heap once parsed into a tree, worked out from a streaming pass that
 * builds nothing: a bound per token (each object, array, field and value is a node or an entry)
 * plus the characters of its strings and names. Its size alone says too little: a megabyte of
 * {@code [{"a":1},...]} becomes a tree of about 24 times that, a megabyte of one long string about
 * twice.
 */
final class TreeCost {
  private TreeCost() {}

  /** An object or array node with its map or list, a bound from measurement. */
  static final long PER_CONTAINER = 128;

  /** A field's map entry and slot (its name is shared between objects, counted as a string once at most). */
  static final long PER_FIELD = 64;

  /**
   * A number node and its slot. Small whole numbers, true, false and null are shared nodes: only
   * the slot.
   */
  static final long PER_NUMBER = 32;

  static final long PER_SLOT = 8;

  /** A string node with its string; the characters at two bytes each (UTF-16 at worst). */
  static final long PER_STRING = 72;

  static final long PER_CHAR = 2;

  /**
   * The bound for this text's tree, or -1 if it is not JSON (the parse that follows says why).
   */
  static long of(String text) {
    long cost = 1024;
    // a string's length from where its token starts to where the next one does: its raw text, at
    // least its characters. Asking the parser for the string itself would build it.
    long openStart = -1;
    long openPer = 0;
    try (JsonParser p = Protocol.JSON.createParser(text)) {
      JsonToken t;
      while ((t = p.nextToken()) != null) {
        long start = p.currentTokenLocation().getCharOffset();
        if (openStart >= 0) {
          cost += openPer + PER_CHAR * Math.max(0, start - openStart);
          openStart = -1;
        }
        switch (t) {
          case START_OBJECT, START_ARRAY -> cost += PER_CONTAINER;
          case PROPERTY_NAME -> {
            openStart = start;
            openPer = PER_FIELD;
          }
          case VALUE_STRING -> {
            openStart = start;
            openPer = PER_STRING;
          }
          case VALUE_NUMBER_INT -> {
            int digits = p.getTextLength();
            // past a long's 18 digits Jackson makes a BigIntegerNode: costed like a string of them
            cost += digits <= 1 ? PER_SLOT : digits <= 18 ? PER_NUMBER : PER_STRING + PER_CHAR * digits;
          }
          case VALUE_NUMBER_FLOAT, VALUE_EMBEDDED_OBJECT -> cost += PER_NUMBER;
          case VALUE_TRUE, VALUE_FALSE, VALUE_NULL -> cost += PER_SLOT;
          default -> {}
        }
      }
      if (openStart >= 0) cost += openPer + PER_CHAR * Math.max(0, text.length() - openStart);
    } catch (RuntimeException e) {
      return -1;
    }
    return cost;
  }
}

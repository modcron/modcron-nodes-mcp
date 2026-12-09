// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.ManagementFactory;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** The bound on a parsed tree's heap holds for the shapes that cost most and least. */
class TreeCostTest {

  static String repeat(String item, int bytes) {
    StringBuilder b = new StringBuilder("[");
    while (b.length() + item.length() + 2 < bytes) {
      if (b.length() > 1) b.append(',');
      b.append(item);
    }
    return b.append(']').toString();
  }

  static long used() {
    for (int i = 0; i < 4; i++) System.gc();
    return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
  }

  @Test
  void theBoundIsAtLeastWhatTheTreeTakes() {
    int mib = 1 << 20;
    List<String> shapes =
        List.of(
            repeat("{\"a\":1}", mib),
            repeat("0", mib),
            repeat("123456", mib),
            repeat("-0.25", mib),
            repeat("18446744073709551615", mib),
            repeat("123456789012345678901234567890", mib),
            repeat("{\"name\":\"x\",\"tags\":[true,null,2.5]}", mib),
            repeat("\"" + "s".repeat(1000) + "\"", mib),
            "{\"text\":\"" + "t".repeat(mib - 20) + "\"}");
    for (String text : shapes) {
      long before = used();
      JsonNode tree = Protocol.JSON.readTree(text);
      long taken = used() - before;
      long bound = TreeCost.of(text);
      assertThat(bound).as(text.substring(0, 30) + ": took " + taken).isGreaterThanOrEqualTo(taken);
      assertThat(bound).as("not wildly over for " + text.substring(0, 30)).isLessThan(Math.max(4L * taken, 4L * text.length()));
      assertThat(tree).isNotNull();
    }
  }

  @Test
  void notJsonIsMinusOne() {
    assertThat(TreeCost.of("{not json")).isEqualTo(-1);
  }
}

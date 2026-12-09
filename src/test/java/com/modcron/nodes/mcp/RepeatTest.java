// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.KitRequest;
import org.junit.jupiter.api.Test;

/** Which requests to a server may be sent again: those that change nothing, never a tool call. */
class RepeatTest {

  static boolean repeatable(String method) {
    return McpClient.marked(KitRequest.post("/mcp"), method).safeToRepeat();
  }

  @Test
  void readingRequestsMayBeSentAgainAToolCallNever() {
    assertThat(repeatable("server/discover")).isTrue();
    assertThat(repeatable("initialize")).isTrue();
    assertThat(repeatable("tools/list")).isTrue();
    assertThat(repeatable("notifications/initialized")).isTrue();
    assertThat(repeatable("tools/call")).isFalse();
    assertThat(repeatable("anything/else")).isFalse();
  }
}

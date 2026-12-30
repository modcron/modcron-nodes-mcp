// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/** One remote tool as a bridge offers it: what of the remote server's entry goes on to agents. */
class BridgedToolTest {
  static final String ENTRY =
      "{\"name\":\"get_quote\",\"title\":\"Quote\",\"description\":\"A share's price.\","
          + "\"inputSchema\":{\"type\":\"object\"},\"outputSchema\":{\"type\":\"object\"},"
          + "\"annotations\":{\"readOnlyHint\":true},"
          + "\"icons\":[{\"src\":\"https://example.com/q.png\",\"mimeType\":\"image/png\"}],"
          + "\"_meta\":{\"vendor.example/internal\":1},\"execution\":{\"taskSupport\":\"required\"}}";

  static JsonNode offered() {
    EndpointRunnerTest.StandIn member =
        new EndpointRunnerTest.StandIn("b1", "mcp-bridge", "{\"prefix\":\"broker_\",\"server\":\"broker\",\"tools\":[\"get_quote\"]}");
    BridgeTools.Listing listing = new BridgeTools.Listing(
        List.of(new BridgeTools.Remote("get_quote", Protocol.JSON.readTree(ENTRY))), List.of(), Instant.EPOCH);
    return BridgedTool.of(member, member.shown(), listing).getFirst().definition();
  }

  @Test
  void theRemoteEntryGoesOnUnderTheOfferedNameWithItsIconsButNotItsOwnMetaOrWhatThisEndpointDoesNotDo() {
    JsonNode t = offered();
    assertThat(t.path("name").asString()).isEqualTo("broker_get_quote");
    assertThat(t.path("title").asString()).isEqualTo("Quote");
    assertThat(t.at("/icons/0/src").asString()).isEqualTo("https://example.com/q.png");
    assertThat(t.at("/annotations/readOnlyHint").asBoolean()).isTrue();
    assertThat(t.has("outputSchema")).isTrue();
    assertThat(t.has("_meta")).as("the remote server's own _meta").isFalse();
    assertThat(t.has("execution")).as("task support, which this endpoint does not offer").isFalse();
  }
}

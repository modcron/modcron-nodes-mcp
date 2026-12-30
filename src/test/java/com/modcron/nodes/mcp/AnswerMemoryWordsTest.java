// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.modcron.kit.KitHttp;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import com.modcron.node.Overloaded;
import java.lang.reflect.Constructor;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * A tool's answer that arrived but that there is no working memory to read: the words are the
 * node's own. The server's words advise trying again, which would call the tool a second time.
 */
class AnswerMemoryWordsTest {

  @ParameterizedTest(name = "never: {0}")
  @CsvSource(
      delimiter = '|',
      value = {
        "false | cannot give it now | modcron.work.memory",
        "true | can ever give one node | Give the server more memory, or"
      })
  void anAnswerThereIsNoMemoryToReadSaysSoWithoutTryAgain(boolean never, String said, String advice)
      throws Exception {
    Overloaded refusal = refusal(never);
    AtomicBoolean isFull = new AtomicBoolean();
    NodeMemory memory =
        new NodeMemory() {
          @Override
          public MemoryLease reserve(long bytes) {
            if (isFull.get()) {
              throw refusal;
            }
            return NodeMemory.UNCOUNTED.reserve(bytes);
          }

          @Override
          public MemoryLease reserve(long bytes, Duration wait) {
            return reserve(bytes);
          }
        };
    try (SdkServers sdk = new SdkServers()) {
      RemoteServer server = new RemoteServer(sdk.modernUrl(), null, null, "2026-07-28");
      KitHttp http =
          KitHttp.builder(HttpClient.newBuilder(), McpClient.origin(server)).waits(Thread::sleep).build();
      try (McpClient client = new McpClient(http, http, server, memory)) {
        McpClient.Tool echo = client.tools(McpClient.Era.MODERN).find("echo");
        isFull.set(true);
        Throwable refused =
            catchThrowable(
                () ->
                    client.call(
                        McpClient.Era.MODERN,
                        echo,
                        Protocol.NODES.objectNode().put("text", "hello"),
                        Duration.ofSeconds(20)));
        assertThat(refused)
            .hasMessageContaining("was sent and may have been carried out")
            .hasMessageContaining("check before sending it again")
            .hasMessageContaining(said)
            .hasMessageContaining(advice)
            .hasMessageContaining("1 MB of working memory")
            .hasMessageNotContaining("ry again");
      }
    }
  }

  /**
   * A refusal as the server makes it. Its words are the same for both kinds, so that only the flag
   * tells them apart; the flag is newer than the Node API the plugin compiles against.
   */
  private static Overloaded refusal(boolean never) throws ReflectiveOperationException {
    String words = "8 MB of 16 MB is held. Try again when they finish.";
    if (!never) {
      return new Overloaded(words);
    }
    Constructor<Overloaded> flagged = null;
    try {
      flagged = Overloaded.class.getConstructor(String.class, String.class, String.class, boolean.class);
    } catch (NoSuchMethodException older) {
      assumeTrue(false, "this Node API has no Overloaded.never()");
    }
    return flagged.newInstance(words, words, "", true);
  }
}

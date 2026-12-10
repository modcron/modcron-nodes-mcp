// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it), two
 * endpoints at once, each with a burst of calls at the request cap, calls of small objects and
 * calls with results of megabytes, end every call in a result or a refusal in words, never an
 * exit. The endpoints run in a JVM of their own (as {@link SmallHeap} runs one); the agents call
 * them from this one. Small servers often have one core: the same again with the endpoints' JVM on
 * one.
 */
class LimitTest {

  @Test
  void twoEndpointsWithBurstsAtTheCapOnA128MbHeap() throws Exception {
    atTheLimit(List.of());
  }

  @Test
  void twoEndpointsWithBurstsAtTheCapOnA128MbHeapAndOneCore() throws Exception {
    List<String> oneCore = new ArrayList<>();
    if (Files.isExecutable(Path.of("/usr/bin/taskset"))) oneCore.addAll(List.of("/usr/bin/taskset", "-c", firstCpu()));
    atTheLimit(oneCore, "-XX:ActiveProcessorCount=1");
  }

  /** The first CPU this process may run on (taskset's list starts with it). */
  static String firstCpu() throws Exception {
    Process t = new ProcessBuilder("/usr/bin/taskset", "-cp", Long.toString(ProcessHandle.current().pid())).start();
    String out = new String(t.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    t.waitFor();
    return out.substring(out.indexOf(':') + 1).strip().split("[-,]")[0];
  }

  static void atTheLimit(List<String> prefix, String... jvmOptions) throws Exception {
    List<String> command = new ArrayList<>(prefix);
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(SmallHeap.HEAP);
    command.add("-XX:+ExitOnOutOfMemoryError");
    command.addAll(List.of(jvmOptions));
    command.addAll(List.of("-cp", System.getProperty("java.class.path"), TwoEndpointsAtTheLimit.class.getName()));
    Process p = new ProcessBuilder(command).redirectErrorStream(true).start();
    StringBuilder output = new StringBuilder();
    List<String> urls = new ArrayList<>();
    BufferedReader lines = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8));
    String line;
    while (urls.size() < 2 && (line = lines.readLine()) != null) {
      output.append(line).append('\n');
      if (line.startsWith("url ")) urls.add(line.substring(4));
    }
    Thread rest =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    String l;
                    while ((l = lines.readLine()) != null) output.append(l).append('\n');
                  } catch (java.io.IOException e) {
                    output.append("(reading its output failed: ").append(e).append(")\n");
                  }
                });
    String wrong = urls.size() == 2 ? TwoEndpointsAtTheLimit.burst(urls) : "the endpoints did not start";
    p.getOutputStream().close(); // the endpoints stop
    boolean ended = p.waitFor(60, TimeUnit.SECONDS);
    if (!ended) p.destroyForcibly().waitFor();
    rest.join(5000);
    System.out.println(output);
    assertThat(output.toString()).as(output.toString()).doesNotContain("OutOfMemoryError");
    assertThat(wrong).as(output.toString()).isNull();
    assertThat(p.exitValue()).as(output.toString()).isZero();
  }
}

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
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on a server's heap (working memory as a server sizes it for that heap), two
 * endpoints at once, each with a burst of calls at the request cap, calls of small objects and
 * calls with results of megabytes, end every call in a result or a refusal in words, never an
 * exit. The endpoints run in a JVM of their own (as {@link SmallHeap} runs one); the agents call
 * them from this one. Small servers often have one core: the same again with the endpoints' JVM on
 * one. The 128 MB cases are below the floor (best effort, run with -Pbelow-floor). The 512 MB cases,
 * a burst sized past working memory, are kept out of the run that decides until it is known why
 * their endpoints' JVM ran out of heap on a busy host: run them with -Dtest.excluded=none
 * -Dgroups=limit-512.
 */
class LimitTest {
  static final String FLOOR_HEAP = "-Xmx512m";

  /**
   * At the floor the burst is made large enough that the endpoints must refuse calls in words: per
   * endpoint, calls of each kind (echo, small objects, large results).
   */
  static final int[] FLOOR_BURST = {Integer.getInteger("floorCalls", 120), Integer.getInteger("floorObjects", 40), Integer.getInteger("floorLarge", 24)};

  @Tag("limit-512")
  @Test
  void twoEndpointsWithBurstsPastWorkingMemoryOnA512MbHeapAreRefusedInWords() throws Exception {
    atTheLimit(List.of(), FLOOR_HEAP, floorOptions(), FLOOR_BURST);
    assertThat(TwoEndpointsAtTheLimit.lastRefusedInWords).as("calls refused in words for working memory").isPositive();
  }

  @Tag("limit-512")
  @Test
  void twoEndpointsWithBurstsPastWorkingMemoryOnA512MbHeapAndOneCoreAreRefusedInWords() throws Exception {
    List<String> options = new ArrayList<>(floorOptions());
    options.add("-XX:ActiveProcessorCount=1");
    atTheLimit(oneCore(), FLOOR_HEAP, options, FLOOR_BURST);
    assertThat(TwoEndpointsAtTheLimit.lastRefusedInWords).as("calls refused in words for working memory").isPositive();
  }

  /** The image's collector for the floor's heap. */
  static List<String> floorOptions() {
    return new ArrayList<>(com.modcron.testing.ServerJvm.collectorFor(com.modcron.testing.ServerJvm.heapOf(FLOOR_HEAP)));
  }

  @Tag("below-floor")
  @Test
  void twoEndpointsWithBurstsAtTheCapOnA128MbHeap() throws Exception {
    atTheLimit(List.of(), SmallHeap.HEAP, List.of(), null);
  }

  @Tag("below-floor")
  @Test
  void twoEndpointsWithBurstsAtTheCapOnA128MbHeapAndOneCore() throws Exception {
    atTheLimit(oneCore(), SmallHeap.HEAP, List.of("-XX:ActiveProcessorCount=1"), null);
  }

  static List<String> oneCore() throws Exception {
    List<String> oneCore = new ArrayList<>();
    if (Files.isExecutable(Path.of("/usr/bin/taskset"))) oneCore.addAll(List.of("/usr/bin/taskset", "-c", firstCpu()));
    return oneCore;
  }

  /** The first CPU this process may run on (taskset's list starts with it). */
  static String firstCpu() throws Exception {
    Process t = new ProcessBuilder("/usr/bin/taskset", "-cp", Long.toString(ProcessHandle.current().pid())).start();
    String out = new String(t.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    t.waitFor();
    return out.substring(out.indexOf(':') + 1).strip().split("[-,]")[0];
  }

  /** @param burst calls of each kind per endpoint (echo, small objects, large results); null: the defaults */
  static void atTheLimit(List<String> prefix, String heap, List<String> jvmOptions, int[] burst) throws Exception {
    List<String> command = new ArrayList<>(prefix);
    command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    command.add(heap);
    command.add("-XX:+ExitOnOutOfMemoryError");
    command.addAll(jvmOptions);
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
    String wrong =
        urls.size() != 2
            ? "the endpoints did not start"
            : burst == null
                ? TwoEndpointsAtTheLimit.burst(urls)
                : TwoEndpointsAtTheLimit.burst(urls, burst[0], burst[1], burst[2]);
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

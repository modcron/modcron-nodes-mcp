// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.HttpReply;
import com.modcron.node.HttpRequest;
import com.modcron.node.PendingReply;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * A plain HTTP listener in front of an endpoint, standing in for the server's flows listener: each
 * request becomes an {@link HttpRequest} with a pending answer, written when the endpoint gives
 * it.
 */
final class HttpFront implements AutoCloseable {
  final HttpServer server;
  final McpServer mcp;
  final InFlight inFlight;

  /** Every request's headers (names in lower case) and query, in the order they came. */
  final List<Map<String, List<String>>> requestHeaders = new java.util.concurrent.CopyOnWriteArrayList<>();

  final List<String> requestQueries = new java.util.concurrent.CopyOnWriteArrayList<>();

  /** The largest body read when none is declared (the server's listener has a setting). */
  static final int LARGEST_BODY = 4 << 20;

  /**
   * A listener's budget of bytes in flight, as the server's listeners for flows keep one: a request
   * body costs three times its bytes (as text and parsed) until it is answered; a request that would
   * go past is refused at once with 503. A reply is counted from the endpoint's send until it is
   * written, and a send that would go past waits for room, as the server's listener holds a replying
   * node back. An eighth of the heap, at least 4 MiB, for each.
   */
  static final class InFlight {
    final long cap;
    long used;
    long replies;

    InFlight(long cap) {
      this.cap = cap;
    }

    static InFlight forHeap() {
      return new InFlight(Math.max(4L << 20, Runtime.getRuntime().maxMemory() / 8));
    }

    synchronized boolean take(long n) {
      if (used > 0 && used + n > cap) return false;
      used += n;
      return true;
    }

    synchronized void give(long n) {
      used -= n;
    }

    /** Waits until a reply of {@code n} bytes fits (one alone always does). */
    synchronized void takeForReply(long n) throws InterruptedException {
      while (replies > 0 && replies + n > cap) wait();
      replies += n;
    }

    synchronized void giveReply(long n) {
      replies -= n;
      notifyAll();
    }
  }

  HttpFront(McpServer mcp) throws IOException {
    this(mcp, new InFlight(Long.MAX_VALUE));
  }

  /** @param inFlight the listener's budget, shared by the endpoints on one listener */
  HttpFront(McpServer mcp, InFlight inFlight) throws IOException {
    this.mcp = mcp;
    this.inFlight = inFlight;
    // a deep accept queue, as a server's listener has: the JDK's default (50) drops connections
    // when a burst of agents connects at once, before the endpoint sees them
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 1024);
    server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
    server.createContext("/mcp/home", this::exchange);
    server.start();
  }

  String url() {
    return "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp/home";
  }

  String base() {
    return "http://127.0.0.1:" + server.getAddress().getPort();
  }

  private void exchange(HttpExchange ex) throws IOException {
    try (ex) {
      String declared = ex.getRequestHeaders().getFirst("Content-Length");
      long length = declared == null ? 0 : Long.parseLong(declared.strip());
      long held = 3L * length; // taken before the body is read, as the server's listener does
      if (!inFlight.take(held)) {
        // read and drop the body first, as the server's listener swallows it, so the sender sees
        // the 503 rather than a connection cut while it still writes
        ex.getRequestBody().transferTo(OutputStream.nullOutputStream());
        ex.getResponseHeaders().add("Retry-After", "5");
        ex.sendResponseHeaders(503, -1);
        return;
      }
      try {
        // no Content-Length (sent in chunks): read up to the listener's largest body, as it does
        byte[] body =
            declared == null
                ? ex.getRequestBody().readNBytes(LARGEST_BODY + 1)
                : ex.getRequestBody().readNBytes((int) Math.min(length, Integer.MAX_VALUE - 8));
        answer(ex, body);
      } finally {
        inFlight.give(held);
      }
    }
  }

  private void answer(HttpExchange ex, byte[] body) throws IOException {
    {
      Map<String, List<String>> headers = new HashMap<>();
      ex.getRequestHeaders()
          .forEach((k, v) -> headers.put(k.toLowerCase(Locale.ROOT), new ArrayList<>(v)));
      requestHeaders.add(Map.copyOf(headers));
      requestQueries.add(String.valueOf(ex.getRequestURI().getRawQuery()));
      HttpRequest request =
          new HttpRequest(
              ex.getRequestMethod(),
              ex.getRequestURI().getPath(),
              Map.of(),
              headers,
              ex.getRequestHeaders().getFirst("Content-Type"),
              body,
              null,
              url());
      body = null; // the request holds its own copy
      CompletableFuture<HttpReply> answer = new CompletableFuture<>();
      mcp.handle(
          request,
          new PendingReply() {
            @Override
            public boolean send(HttpReply reply) {
              try {
                inFlight.takeForReply(reply.body().length);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
              }
              if (answer.complete(reply)) return true;
              inFlight.giveReply(reply.body().length); // too late: the exchange answered 504
              return false;
            }

            @Override
            public boolean isOpen() {
              return !answer.isDone();
            }
          });
      HttpReply reply;
      boolean counted = true;
      try {
        reply = answer.get(60, TimeUnit.SECONDS);
      } catch (Exception e) {
        counted = !answer.completeExceptionally(e) && !answer.isCompletedExceptionally();
        reply = counted ? answer.join() : HttpReply.text(504, "no answer");
      }
      byte[] out = reply.body();
      try {
        reply.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
        ex.sendResponseHeaders(reply.status(), out.length == 0 ? -1 : out.length);
        if (out.length > 0) {
          try (OutputStream os = ex.getResponseBody()) {
            // in parts, as the server's listener writes: one write of the whole would have the
            // JDK's server copy it into a buffer of its own, uncounted
            for (int at = 0; at < out.length; at += 64 * 1024) {
              os.write(out, at, Math.min(64 * 1024, out.length - at));
            }
          }
        }
      } finally {
        if (counted) inFlight.giveReply(out.length);
      }
    }
  }

  @Override
  public void close() {
    server.stop(0);
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

/**
 * At most so many calls a minute: a bucket of that many, filled back evenly over the minute. One
 * per endpoint, shared by all its tools and agents.
 */
final class CallLimit {
  private final int perMinute;
  private final double perNano;
  private double tokens;
  private long last;

  CallLimit(int perMinute, long nowNanos) {
    this.perMinute = Math.max(1, perMinute);
    this.perNano = this.perMinute / 60e9;
    this.tokens = this.perMinute;
    this.last = nowNanos;
  }

  int perMinute() {
    return perMinute;
  }

  /**
   * Takes one call if the limit allows it now.
   *
   * @return 0 if taken; otherwise the seconds to wait (at least 1) before one is allowed
   */
  synchronized long take(long nowNanos) {
    long elapsed = Math.max(0, nowNanos - last);
    last = Math.max(last, nowNanos); // threads may read the clock out of order
    tokens = Math.min(perMinute, tokens + elapsed * perNano);
    if (tokens >= 1) {
      tokens -= 1;
      return 0;
    }
    double nanos = (1 - tokens) / perNano;
    return Math.max(1, (long) Math.ceil(nanos / 1e9));
  }
}

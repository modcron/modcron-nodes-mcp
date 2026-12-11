// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.node.Attachment;
import com.modcron.node.MemoryLease;
import com.modcron.node.NodeMemory;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/** Working memory that gives every reservation and counts what is held, for tests. */
final class CountingMemory implements NodeMemory {
  private final AtomicLong held = new AtomicLong();
  private final AtomicLong peak = new AtomicLong();

  long held() {
    return held.get();
  }

  long peak() {
    return peak.get();
  }

  @Override
  public MemoryLease reserve(long bytes) {
    peak.accumulateAndGet(held.addAndGet(bytes), Math::max);
    return new MemoryLease() {
      private boolean closed;
      private long size = bytes;

      @Override
      public synchronized long bytes() {
        return size;
      }

      @Override
      public synchronized void grow(long more) {
        if (closed) return;
        size += more;
        peak.accumulateAndGet(held.addAndGet(more), Math::max);
      }

      @Override
      public Attachment attachment(String name, String type, byte[] b) {
        throw new UnsupportedOperationException();
      }

      @Override
      public synchronized void close() {
        if (!closed) held.addAndGet(-size);
        closed = true;
      }
    };
  }

  @Override
  public MemoryLease reserve(long bytes, Duration wait) {
    return reserve(bytes);
  }
}

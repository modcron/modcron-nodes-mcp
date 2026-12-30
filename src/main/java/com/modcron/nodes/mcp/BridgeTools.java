// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;

/**
 * The remote tool lists of the running MCP Bridge nodes, for the endpoints they name: a bridge node
 * reads its server's list (an endpoint cannot: it has no HTTP client and no services) and puts it
 * here; the endpoint reads it at each request. Keyed by namespace and node id, as a {@link
 * com.modcron.node.Member} names its node.
 *
 * <p>This is a table inside the plugin, not a Node API channel: it relies on the endpoint and its
 * member nodes being this plugin's own classes, loaded once, which they are by design. A test on a
 * real server keeps proving it. An entry lives while its node runs: the node puts it at start and
 * removes it at stop, and a node gone without a stop leaves an entry no member names, which no
 * endpoint reads.
 */
final class BridgeTools {
  private BridgeTools() {}

  /**
   * One remote tool as the bridge offers it.
   *
   * @param remoteName its name on the remote server
   * @param definition its entry in the remote server's list, as sent
   */
  record Remote(String remoteName, JsonNode definition) {}

  /**
   * What a bridge read last.
   *
   * @param tools the ticked tools the server listed, in its order
   * @param gone the ticked tools the server did not list
   * @param readAt when the list was read (null: never read)
   */
  record Listing(List<Remote> tools, List<String> gone, Instant readAt) {
    static final Listing NONE = new Listing(List.of(), List.of(), null);

    Remote find(String remoteName) {
      for (Remote r : tools) if (r.remoteName().equals(remoteName)) return r;
      return null;
    }
  }

  /** A listing and the running node instance that put it. */
  private record Entry(Object owner, Listing listing) {}

  private static final Map<String, Entry> LISTINGS = new ConcurrentHashMap<>();

  private static String key(String namespaceId, String nodeId) {
    return namespaceId + "\n" + nodeId;
  }

  /**
   * Claims the entry for a node instance that starts, with the list it starts with: from here only
   * it replaces or removes it.
   */
  static void claim(String namespaceId, String nodeId, Object owner, Listing listing) {
    LISTINGS.put(key(namespaceId, nodeId), new Entry(owner, listing));
  }

  /**
   * Replaces the list if {@code owner} holds the entry; false (nothing changed) otherwise. A read
   * still under way when its instance is stopped (a stop does not wait for it) finishes after the
   * new instance has claimed the entry, and must not put back the old list.
   */
  static boolean replace(String namespaceId, String nodeId, Object owner, Listing listing) {
    Entry ours = new Entry(owner, listing);
    return LISTINGS.computeIfPresent(key(namespaceId, nodeId), (k, e) -> e.owner() == owner ? ours : e) == ours;
  }

  /** The node's listing; {@link Listing#NONE} when it has none (not running, or nothing read). */
  static Listing get(String namespaceId, String nodeId) {
    Entry e = LISTINGS.get(key(namespaceId, nodeId));
    return e == null ? Listing.NONE : e.listing();
  }

  /**
   * Removes the entry if {@code owner} put it: a node redeployed may start before the old instance's
   * stop has run, and that stop must not remove the new instance's list.
   */
  static void remove(String namespaceId, String nodeId, Object owner) {
    LISTINGS.computeIfPresent(key(namespaceId, nodeId), (k, e) -> e.owner() == owner ? null : e);
  }
}

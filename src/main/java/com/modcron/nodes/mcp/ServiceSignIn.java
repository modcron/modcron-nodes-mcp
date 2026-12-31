// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.kit.Tokens;
import com.modcron.node.FormView;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The access token of a service that signs in, for one client: the server's current one, and once
 * the remote server has refused it (401), a renewed one. The server keeps, refreshes and renews
 * the sign-in; this only asks it.
 *
 * <p>A client renews at most once. The server's renewal gives the current token again when the
 * sign-in was renewed a moment ago, so a token back unchanged is not called renewed. A renewed token
 * that is refused as well (in this client or at a later message) means the sign-in itself is no
 * longer good: someone must sign the service in again, and asking again would only loop.
 */
final class ServiceSignIn implements Tokens {
  /** Where the tokens come from: a running node's host, or a configuration form. */
  interface Source {
    String current() throws NodeError;

    String renewed() throws NodeError;

    /** Whether {@link #renewed} can give another token than {@link #current} (a form cannot). */
    default boolean renews() {
      return true;
    }
  }

  /** What a renewal after a refused token came to. */
  enum Renewal {
    /** Another token: the next message uses it. */
    RENEWED,
    /** The same token back (renewed a moment ago): nothing new to try now. */
    UNCHANGED,
    /** The refused token was itself a renewed one: the sign-in needs a person. */
    RENEWED_ONE_REFUSED,
    /** This source cannot renew (a configuration form). */
    CANNOT
  }

  /**
   * By service, a digest of the last token a renewal gave, until a call with it works: one refused
   * again means the sign-in, not the token, is no longer good. Never the token itself. One entry per
   * service that signs in, so it stays as small as the services.
   */
  private static final Map<String, String> RENEWED = new ConcurrentHashMap<>();

  private final String service;
  private final String key;
  private final Source source;
  private boolean refused;
  private boolean renewed;
  private String lastGiven;

  /** @param key what tells this service from another of the same name (its address) */
  ServiceSignIn(String service, String key, Source source) {
    this.service = service;
    this.key = service + " " + key;
    this.source = source;
  }

  ServiceSignIn(String service, Source source) {
    this(service, "", source);
  }

  static ServiceSignIn of(NodeHost<?> host, String service, String address) {
    return new ServiceSignIn(
        service,
        address,
        new Source() {
          @Override
          public String current() throws NodeError {
            return host.accessToken(service);
          }

          @Override
          public String renewed() throws NodeError {
            return host.renewAccessToken(service);
          }
        });
  }

  /** A form cannot ask for a renewal: it gets the current token again. */
  static ServiceSignIn of(FormView form, String service, String address) {
    return new ServiceSignIn(
        service,
        address,
        new Source() {
          @Override
          public String current() throws NodeError {
            return form.accessToken(service);
          }

          @Override
          public String renewed() throws NodeError {
            return form.accessToken(service);
          }

          @Override
          public boolean renews() {
            return false;
          }
        });
  }

  @Override
  public synchronized String token() throws NodeError {
    try {
      if (refused && !renewed) {
        renewed = true;
        String r = source.renewed();
        if (source.renews() && !r.equals(lastGiven)) RENEWED.put(key, digest(r));
        lastGiven = r;
        return r;
      }
      lastGiven = source.current();
      return lastGiven;
    } catch (NeedsSigningIn e) {
      throw wayOut(e);
    } catch (NodeError e) {
      // the provider's token address could not be reached: nothing was sent, and it may pass
      throw new TokenUnavailable(
          "Send the message again later: could not get a token for the service '" + service
              + "', so nothing was sent: " + e.getMessage(),
          e);
    }
  }

  /**
   * The server's "needs signing in", with what to do first: a person signs the service in.
   * Still a {@link NeedsSigningIn}, which callers test by its type, never by its words.
   */
  static NeedsSigningIn wayOut(NeedsSigningIn e) {
    String said = e.getMessage() == null ? "" : e.getMessage();
    if (said.startsWith(WAY_OUT_START)) return e;
    return new NeedsSigningIn(
        e.service(),
        WAY_OUT_START + " the MCP server service '" + e.service() + "' in Settings › Services."
            + " Nothing was sent: " + said);
  }

  private static final String WAY_OUT_START = "Sign in to";

  /** The service a node names, with the way out first when it needs signing in. */
  static RemoteServer service(NodeHost<?> host, String name) throws NodeError {
    try {
      return host.service(name, RemoteServer.class);
    } catch (NeedsSigningIn e) {
      throw wayOut(e);
    }
  }

  /** No token could be had now (the provider could not be reached): nothing was sent. */
  static final class TokenUnavailable extends NodeError {
    private static final long serialVersionUID = 1L;

    TokenUnavailable(String message, Throwable cause) {
      super(message, cause);
    }
  }

  @Override
  public synchronized void refused(String token) {
    refused = true;
  }

  /**
   * A tool call with the current token was answered: a renewed token that works is no longer
   * suspect. Only a tool call counts, as some servers answer the requests that only read without
   * looking at the token.
   */
  synchronized void worked() {
    if (lastGiven != null) RENEWED.remove(key, digest(lastGiven));
  }

  /**
   * After a 401 to a call that is not sent again (a tool call), or once the kit's own renewal was
   * refused too: renews now if that can still help, so the next message has a fresh token.
   *
   * @throws NeedsSigningIn when the sign-in cannot be renewed
   * @throws TokenUnavailable when the provider cannot be reached now
   */
  synchronized Renewal renewAfterRefusal() throws NodeError {
    if (!source.renews()) return Renewal.CANNOT;
    String refusedToken = lastGiven;
    if (renewed || (refusedToken != null && digest(refusedToken).equals(RENEWED.get(key)))) {
      return Renewal.RENEWED_ONE_REFUSED;
    }
    refused = true;
    String r = token();
    return r.equals(refusedToken) ? Renewal.UNCHANGED : Renewal.RENEWED;
  }

  private static String digest(String token) {
    try {
      return java.util.HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(token.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}

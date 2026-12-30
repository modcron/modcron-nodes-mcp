// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import com.modcron.kit.Tokens;
import com.modcron.node.FormView;
import com.modcron.node.NeedsSigningIn;
import com.modcron.node.NodeError;
import com.modcron.node.NodeHost;

/**
 * The access token of a service that signs in, for one client: the server's current one, and once
 * the remote server has refused it (401), a renewed one. The server keeps, refreshes and renews
 * the sign-in; this only asks it.
 *
 * <p>A client renews at most once: the server's renewal gives the current token again when the
 * sign-in was renewed a moment ago, so asking again in a loop gains nothing.
 */
final class ServiceSignIn implements Tokens {
  /** Where the tokens come from: a running node's host, or a configuration form. */
  interface Source {
    String current() throws NodeError;

    String renewed() throws NodeError;
  }

  private final String service;
  private final Source source;
  private boolean refused;
  private boolean renewed;

  ServiceSignIn(String service, Source source) {
    this.service = service;
    this.source = source;
  }

  static ServiceSignIn of(NodeHost<?> host, String service) {
    return new ServiceSignIn(
        service,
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
  static ServiceSignIn of(FormView form, String service) {
    return new ServiceSignIn(
        service,
        new Source() {
          @Override
          public String current() throws NodeError {
            return form.accessToken(service);
          }

          @Override
          public String renewed() throws NodeError {
            return form.accessToken(service);
          }
        });
  }

  @Override
  public synchronized String token() throws NodeError {
    try {
      if (refused && !renewed) {
        renewed = true;
        return source.renewed();
      }
      return source.current();
    } catch (NeedsSigningIn e) {
      throw e;
    } catch (NodeError e) {
      // the provider's token address could not be reached: nothing was sent, and it may pass
      throw new TokenUnavailable(
          "Send the message again later: could not get a token for the service '" + service
              + "', so nothing was sent: " + e.getMessage(),
          e);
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
   * After a 401 to a call that is not sent again (a tool call): renews now, unless this client
   * already did, so the next message has a fresh token.
   *
   * @return true if it renewed now; false if a renewed token was refused too
   * @throws NeedsSigningIn when the sign-in cannot be renewed
   */
  synchronized boolean renewAfterRefusal() throws NodeError {
    if (renewed) return false;
    refused = true;
    token();
    return true;
  }
}

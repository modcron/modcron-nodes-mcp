// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.mcp;

import java.io.InputStream;
import java.util.Properties;

/** This plugin's version, as the build wrote it. */
final class Version {
  private Version() {}

  static final String PLUGIN = read();

  private static String read() {
    try (InputStream in = Version.class.getResourceAsStream("version.properties")) {
      if (in == null) return "unknown";
      Properties p = new Properties();
      p.load(in);
      return p.getProperty("version", "unknown");
    } catch (java.io.IOException e) {
      return "unknown";
    }
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.node.NodeError;

/**
 * The node, or its Airtable account service, is set to something that cannot be used as it is: asking again does not
 * help until somebody changes a setting or what it names. AirtableIn treats it as that; an error that
 * may pass by itself must not be one of these.
 */
final class Unusable extends NodeError {
  private static final long serialVersionUID = 1L;

  Unusable(String message) {
    super(message);
  }

  Unusable(String message, Throwable cause) {
    super(message, cause);
  }
}

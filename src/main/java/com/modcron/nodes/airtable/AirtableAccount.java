// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.node.Field;
import com.modcron.node.FieldKind;
import com.modcron.node.ServiceType;

/**
 * An Airtable account: a personal access token, and the API server it is reached through. Every
 * Airtable node names one; nodes hold no token.
 */
@ServiceType(
    id = "airtable-account",
    name = "Airtable account",
    description =
        "An Airtable account, reached with a personal access token (made at airtable.com/create/tokens)."
            + " The Airtable nodes act as the token's owner, on the bases the token was given. Give the"
            + " token the scopes data.records:read (to read), data.records:write (to create, update and"
            + " delete) and, to name a base by its name rather than its id, schema.bases:read.",
    icon = "brand-airtable")
public record AirtableAccount(
    @Field(
            label = "Personal access token",
            kind = FieldKind.SECRET,
            required = true,
            help =
                "A personal access token (it starts with pat). Make one at airtable.com/create/tokens,"
                    + " give it the scopes data.records:read and data.records:write and the bases it may"
                    + " reach. Kept in the server's encrypted secrets file; never shown again, never written to a log line,"
                    + " an error or a Modcron message. A new token is used from the next poll or message"
                    + " on, with no reset (also by a trigger that had ended its polling because the old one was refused). Airtable's old API keys (key...) no longer work.")
        String token,
    @Field(
            label = "API server",
            defaultValue = "\"" + AirtableAccount.AIRTABLE + "\"",
            help =
                "Where the Airtable web API is: Airtable's own, " + AirtableAccount.AIRTABLE
                    + ", unless a gateway or a self-hosted compatible server stands in front of it. Put no"
                    + " token in it: it has its own field.")
        String apiServer) {

  /** Airtable's own API server. */
  public static final String AIRTABLE = "https://api.airtable.com";

  /** The API server, Airtable's own when none is set. */
  public String server() {
    return apiServer == null || apiServer.isBlank() ? AIRTABLE : apiServer.strip();
  }

  /** Without the token: for anything printed. */
  @Override
  public String toString() {
    return "AirtableAccount[apiServer=" + server() + "]";
  }
}

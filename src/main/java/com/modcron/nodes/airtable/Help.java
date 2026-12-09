// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

/** Help texts the Airtable node types share. */
final class Help {
  private Help() {}

  static final String ACCOUNT =
      "The Airtable account to act as. Create an Airtable account service under Services: it holds"
          + " the personal access token. Nodes hold no token.";

  static final String BASE =
      "The Airtable base: its id (appXXXXXXXXXXXXXX, from the base's address or its API"
          + " documentation) or its name. A name is looked up with Airtable (the token then needs the"
          + " scope schema.bases:read) and must name exactly one base the token can see; an id needs no lookup.";

  static final String NOT_TRIED =
      " Not yet tried against the real Airtable: its tests run against a stand-in.";
}

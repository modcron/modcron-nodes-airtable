// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import java.time.Duration;
import java.util.Optional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Airtable's error answers in words. Airtable answers {"error": {"type": "...", "message": "..."}}
 * (or {"error": "NOT_FOUND"}); each type it gives is said here in a sentence that says what to do.
 */
final class Words {
  private Words() {}

  private static final JsonMapper JSON = JsonMapper.builder().build();

  /** What Airtable's error answer says: its type and message, either may be empty. */
  record Said(String type, String message) {}

  static Said said(String answer) {
    if (answer == null || !answer.strip().startsWith("{")) {
      return new Said("", "");
    }
    try {
      JsonNode e = JSON.readTree(answer).path("error");
      if (e.isString()) {
        return new Said(e.asString(""), "");
      }
      return new Said(e.path("type").asString(""), e.path("message").asString("").strip());
    } catch (RuntimeException notJson) {
      return new Said("", "");
    }
  }

  /**
   * The words for the kit's {@code errorWords}: "Airtable answered 422 (UNKNOWN_FIELD_NAME): a field
   * named in the request is not in the table ...", never null for a status Airtable gives.
   */
  static String of(int status, String answer) {
    Said s = said(answer);
    String head = "Airtable answered " + status + (s.type().isEmpty() ? "" : " (" + s.type() + ")");
    String what = what(status, s.type());
    String says =
        s.message().isEmpty() ? "" : " Airtable says: " + s.message() + (s.message().endsWith(".") ? "" : ".");
    if (what == null) {
      return s.message().isEmpty() ? null : head + ": " + s.message();
    }
    return head + ": " + what + says;
  }

  private static String what(int status, String type) {
    return switch (type) {
      case "AUTHENTICATION_REQUIRED" ->
          "the personal access token was not accepted: it may be wrong, revoked or expired. Make a new"
              + " one at airtable.com/create/tokens and give it to the Airtable account service.";
      case "INVALID_PERMISSIONS_OR_MODEL_NOT_FOUND", "INVALID_PERMISSIONS", "NOT_AUTHORIZED" ->
          "the token cannot do this here, or what it names does not exist. Check the base id, the table,"
              + " that the token was given access to this base, and that it has the scope"
              + " data.records:read (data.records:write to create, update or delete).";
      case "NOT_FOUND", "TABLE_NOT_FOUND", "MODEL_ID_NOT_FOUND" ->
          "there is nothing at that address: check the base id, the table's name or id, and the record id.";
      case "ROW_DOES_NOT_EXIST" -> "there is no record with that id (it may have been deleted).";
      case "VIEW_NAME_NOT_FOUND", "INVALID_VIEW" -> "the table has no view with that name or id.";
      case "UNKNOWN_FIELD_NAME" ->
          "a field named in the request is not in the table. Field names must match exactly,"
              + " including capitals and spaces.";
      case "INVALID_VALUE_FOR_COLUMN" ->
          "a value does not suit its field's type, or the field is computed (a formula, a lookup, a"
              + " created or last modified time ...) and cannot be written. Turn on Convert values"
              + " (typecast) to let Airtable convert text to the field's type.";
      case "INVALID_MULTIPLE_CHOICE_OPTIONS" ->
          "a choice is not one of the field's options. Use one of its options, or turn on Convert values"
              + " (typecast) to let Airtable add the new choice.";
      case "INVALID_FILTER_BY_FORMULA" ->
          "the filter formula was refused: it is not a formula Airtable can read, or it names a field"
              + " the table does not have.";
      case "INVALID_REQUEST_BODY", "INVALID_REQUEST_UNKNOWN", "INVALID_REQUEST_MISSING_FIELDS", "INVALID_RECORDS" ->
          "Airtable could not read the request.";
      case "REQUEST_BODY_TOO_LARGE" -> "the request is larger than Airtable takes (about 1 MB).";
      case "RATE_LIMIT_REACHED" ->
          "more than 5 requests a second were made to this base (Airtable counts every user and"
              + " program of the base together); Airtable blocks the base for 30 s.";
      case "SERVICE_UNAVAILABLE", "SERVER_ERROR", "BAD_GATEWAY" ->
          "Airtable is having trouble; this is not a problem with the request.";
      default -> byStatus(status);
    };
  }

  private static String byStatus(int status) {
    if (status == 401) {
      return "the personal access token was not accepted: it may be wrong, revoked or expired.";
    }
    if (status == 403) {
      return "the token may not do this: check the base, the table and the token's scopes and bases.";
    }
    if (status == 404) {
      return "there is nothing at that address: check the base id, the table and the record id.";
    }
    if (status == 413) {
      return "the request is larger than Airtable takes.";
    }
    if (status == 429) {
      return "Airtable asks us to slow down.";
    }
    if (status >= 500) {
      return "Airtable is having trouble; this is not a problem with the request.";
    }
    return null;
  }

  /** The wait Airtable's answer asks for: 30 s for its rate limit (it sends no Retry-After). */
  static Optional<Duration> retryAfter(String answer) {
    return "RATE_LIMIT_REACHED".equals(said(answer).type())
        ? Optional.of(Gate.PENALTY)
        : Optional.empty();
  }
}

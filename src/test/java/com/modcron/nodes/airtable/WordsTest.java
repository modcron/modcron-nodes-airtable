// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Every error Airtable gives, in words. */
class WordsTest {
  static String err(String type, String message) {
    return "{\"error\":{\"type\":\"" + type + "\",\"message\":\"" + message + "\"}}";
  }

  @Test
  void everyTypeAirtableDocumentsHasItsOwnSentence() {
    List<String[]> cases =
        List.of(
            new String[] {"401", "AUTHENTICATION_REQUIRED", "token was not accepted"},
            new String[] {"403", "INVALID_PERMISSIONS_OR_MODEL_NOT_FOUND", "was given access to this base"},
            new String[] {"403", "NOT_AUTHORIZED", "cannot do this here"},
            new String[] {"404", "NOT_FOUND", "nothing at that address"},
            new String[] {"404", "TABLE_NOT_FOUND", "nothing at that address"},
            new String[] {"413", "REQUEST_BODY_TOO_LARGE", "larger than Airtable takes"},
            new String[] {"422", "INVALID_REQUEST_BODY", "could not read the request"},
            new String[] {"422", "INVALID_VALUE_FOR_COLUMN", "does not suit its field's type"},
            new String[] {"422", "UNKNOWN_FIELD_NAME", "not in the table"},
            new String[] {"422", "INVALID_MULTIPLE_CHOICE_OPTIONS", "not one of the field's options"},
            new String[] {"422", "ROW_DOES_NOT_EXIST", "no record with that id"},
            new String[] {"422", "INVALID_FILTER_BY_FORMULA", "filter formula was refused"},
            new String[] {"422", "VIEW_NAME_NOT_FOUND", "no view"},
            new String[] {"429", "RATE_LIMIT_REACHED", "5 requests a second"},
            new String[] {"500", "SERVER_ERROR", "Airtable is having trouble"},
            new String[] {"502", "BAD_GATEWAY", "Airtable is having trouble"},
            new String[] {"503", "SERVICE_UNAVAILABLE", "Airtable is having trouble"});
    for (String[] c : cases) {
      String w = Words.of(Integer.parseInt(c[0]), err(c[1], "Airtable's own text."));
      assertThat(w).as(c[1]).startsWith("Airtable answered " + c[0] + " (" + c[1] + "): ").contains(c[2]).contains("Airtable says: Airtable's own text.");
    }
  }

  @Test
  void theOtherShapesAndTypesAreStillSaid() {
    assertThat(Words.of(404, "{\"error\":\"NOT_FOUND\"}")).startsWith("Airtable answered 404 (NOT_FOUND): there is nothing");
    assertThat(Words.of(422, err("SOMETHING_NEW", "A new rule."))).isEqualTo("Airtable answered 422 (SOMETHING_NEW): A new rule.");
    assertThat(Words.of(401, "")).contains("token was not accepted");
    assertThat(Words.of(504, "<html>gateway</html>")).contains("Airtable is having trouble");
    assertThat(Words.of(418, "")).isNull(); // the kit's own words
  }

  @Test
  void aRateLimitMeansThirtySeconds() {
    assertThat(Words.retryAfter(err("RATE_LIMIT_REACHED", "x"))).contains(Duration.ofSeconds(30));
    assertThat(Words.retryAfter(err("SERVICE_UNAVAILABLE", "x"))).isEmpty();
    assertThat(Words.retryAfter("not json")).isEmpty();
  }
}

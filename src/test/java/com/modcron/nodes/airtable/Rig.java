// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import com.modcron.kit.Sleeper;
import com.modcron.node.NodeType;
import com.modcron.testing.NodeHarness;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Harnesses for the two node types on the stand-in Airtable. */
final class Rig {
  private Rig() {}

  /** The waits Airtable In's calls were asked for (a short one is slept, a long one only noted). */
  static final List<Duration> WAITS = new CopyOnWriteArrayList<>();

  /** Airtable In for tests: a wait of the rate limit is slept, a long one (a 429's) is only noted. */
  @NodeType(id = "airtable-in-test", name = "Airtable In", category = "airtable")
  public static class TestIn extends AirtableIn {
    @Override
    public Sleeper waits() {
      return d -> {
        if (d.compareTo(Duration.ofSeconds(1)) > 0) {
          WAITS.add(d);
        } else {
          Thread.sleep(d.toMillis());
        }
      };
    }
  }

  /** A harness for Airtable In (the test subclass) with the service "acct". */
  static NodeHarness.Builder in(FakeAirtable a, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.put("base", FakeAirtable.BASE);
    c.put("lastModifiedField", "Modified");
    c.putAll(config);
    return NodeHarness.of(TestIn.class).config(c).service("acct", a.account());
  }

  /** A harness for the Airtable node with the service "acct". */
  static NodeHarness.Builder node(FakeAirtable a, Map<String, ?> config) {
    Map<String, Object> c = new HashMap<>();
    c.put("account", "acct");
    c.put("base", FakeAirtable.BASE);
    c.putAll(config);
    return NodeHarness.of(Airtable.class).config(c).service("acct", a.account());
  }
}

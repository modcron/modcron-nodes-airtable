// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.airtable;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it),
 * three at once, Airtable In reading 10,000 records, a list refused for its size and a list within
 * it, end in a result or a refusal in words, never an exit.
 */
class LimitTest {

  @Test
  void anInBurstAndTwoListsAtTheirLimitAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(SmallHeap.HEAP, 900, TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoListsJustUnderTheCapAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoListsAtTheCap.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  @Test
  void twoListsOfWhatTheShareHoldsAloneAtOnceOnA128MbHeapGiveOneAndTheOtherOrWords() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoListsAtTheCap.class, "share");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}

// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on a server with working memory as a server sizes it, three kinds of work at
 * once, Home Assistant In in a burst of 30,000 state changes of 7,000 entities, and the node's get
 * states with answers within what it holds, near it and over it. Each ends in a result or a refusal
 * in words, never an exit. At 512 MB (the proven floor) the answer just under the share is given whole.
 */
class LimitTest {

  @Test
  void aBurstAndAnswersAtAndOverTheirLimitAtOnceOnA512MbHeap() throws Exception {
    SmallHeap.Result r = Heap512.run(300, TwoAtTheLimit.class, "512");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }

  /** Below the 512 MB floor: best effort. */
  @Tag("below-floor")
  @Test
  void aBurstAndTwoAnswersAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheLimit.class, "128");
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}

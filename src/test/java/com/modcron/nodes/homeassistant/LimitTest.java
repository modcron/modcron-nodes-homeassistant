// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.kit.testing.SmallHeap;
import org.junit.jupiter.api.Test;

/**
 * The limit test: on the smallest server (a 128 MB heap, working memory as a server sizes it),
 * three at once, Home Assistant In in a burst of 30,000 state changes of 7,000 entities, and the
 * node's get states with an answer within what it holds and one over, end in a result or a refusal
 * in words, never an exit.
 */
class LimitTest {

  @Test
  void aBurstAndTwoAnswersAtTheirLimitAtOnceOnA128MbHeap() throws Exception {
    SmallHeap.Result r = SmallHeap.run(TwoAtTheLimit.class);
    System.out.println(r.output());
    assertThat(r.outOfMemory()).as(r.output()).isFalse();
    assertThat(r.exitCode()).as(r.output()).isZero();
  }
}

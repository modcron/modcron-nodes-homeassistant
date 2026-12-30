// SPDX-License-Identifier: Apache-2.0
package com.modcron.nodes.homeassistant;

import static org.assertj.core.api.Assertions.assertThat;

import com.modcron.testing.NodeHarness;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * An answer that is one very long text can end a small server while it is parsed, whatever the
 * working memory says, so ordinary answers have a stop.
 */
class AnswerStopTest {

  @Test
  void anAnswerOverTheStopIsRefusedInWords() throws Exception {
    try (StandInHa ha = new StandInHa()) {
      ha.statesBytes = Api.ANSWER_STOP_BYTES + 1024 * 1024;
      try (NodeHarness h = Rig.node(ha, Map.of("operation", "get states")).start()) {
        h.send("{}");
        assertThat(h.nextError().error().what()).contains("is larger than 60 MB, the most this node reads. Use get state for single entities, or render template");
      }
    }
  }
}

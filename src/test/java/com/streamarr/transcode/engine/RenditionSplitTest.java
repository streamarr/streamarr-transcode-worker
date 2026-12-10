package com.streamarr.transcode.engine;

import static com.streamarr.transcode.engine.InitializationSegmentFixtures.initializationSegment;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Splits an initialization segment that the pinned worker image wrote;
 * src/test/resources/initialization-segments/README.md describes it and how to record it again.
 */
@Tag("UnitTest")
@DisplayName("Rendition Split Tests")
class RenditionSplitTest {

  // The split reads only whether a copy strips Dolby Vision, which no encode does.
  private static final VideoDecision ENCODE = VideoDecisionFixtures.encodeBuilder().build();

  @Test
  @DisplayName(
      "Should write a pre-skip of 0 in the Opus track of each rendition that holds none of its"
          + " priming and leave every other initialization segment as FFmpeg wrote it")
  void shouldWriteAPreSkipOf0ForEachRenditionThatHoldsNoneOfItsPrimingAndLeaveTheOthers() {
    // The output holds libsvtav1's video, then an Opus, an E-AC-3 and an ALAC track.
    var split =
        RenditionSplit.of(
            ENCODE,
            initializationSegment("renditions-libsvtav1-opus-eac3-alac.mp4"),
            List.of(1, 2, 3));
    var opus = split.renditions().getFirst().segment();

    var unprimed = split.withoutPrimingOf(Set.of(1));

    assertThat(unprimed.variant()).isSameAs(split.variant());
    assertThat(unprimed.renditions())
        .extracting(rendition -> rendition.segment().bytes())
        .containsExactly(
            InitializationSegmentSplit.withOpusPreSkipOf0(opus).bytes(),
            split.renditions().get(1).segment().bytes(),
            split.renditions().get(2).segment().bytes());
    assertThat(split.withoutPrimingOf(Set.of())).isEqualTo(split);
  }
}

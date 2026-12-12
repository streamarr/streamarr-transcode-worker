package com.streamarr.transcode.engine.fmp4;

import static com.streamarr.transcode.engine.fmp4.InitializationSegmentFixtures.initializationSegment;
import static com.streamarr.transcode.engine.fmp4.InitializationSegmentFixtures.withEveryPreSkipOf;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.VideoDecisionFixtures;
import java.util.List;
import java.util.Map;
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
  // A rendition that drops libopus's first packet drops 960 samples, more than its 312 of priming.
  private static final int OPUS_PACKET_SAMPLES = 960;

  @Test
  @DisplayName(
      "Should write a pre-skip of 0 only in the renditions that hold none of their priming when a"
          + " job holds several renditions")
  void shouldWriteAPreSkipOf0OnlyInTheRenditionsThatHoldNoneOfTheirPrimingWhenAJobHoldsSeveral() {
    // The output holds libsvtav1's video, then an Opus, an E-AC-3 and an ALAC track.
    var split =
        RenditionSplit.of(
            ENCODE,
            initializationSegment("renditions-libsvtav1-opus-eac3-alac.mp4"),
            List.of(1, 2, 3));
    var opus = split.renditions().getFirst().segment().bytes();

    var unprimed = split.withoutPrimingOf(Map.of(1, OPUS_PACKET_SAMPLES));

    assertThat(withEveryPreSkipOf(opus, 0)).as("the Opus track's patched bytes").isNotEqualTo(opus);
    assertThat(unprimed.variant()).isSameAs(split.variant());
    assertThat(unprimed.renditions())
        .extracting(rendition -> rendition.segment().bytes())
        .containsExactly(
            withEveryPreSkipOf(opus, 0),
            split.renditions().get(1).segment().bytes(),
            split.renditions().get(2).segment().bytes());
    assertThat(split.withoutPrimingOf(Map.of())).isEqualTo(split);
  }
}

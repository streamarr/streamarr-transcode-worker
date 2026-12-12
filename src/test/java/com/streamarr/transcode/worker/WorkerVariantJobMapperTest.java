package com.streamarr.transcode.worker;

import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import build.buf.gen.streamarr.transcode.v1.AudioDecision;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.AudioRendition;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("Worker Variant Job Mapper Tests")
class WorkerVariantJobMapperTest {

  @Test
  @DisplayName(
      "Should keep immutable decisions in source order when the job lists copies out of order")
  void shouldKeepImmutableDecisionsInSourceOrderWhenTheJobListsCopiesOutOfOrder() {
    var job = variantJobBuilder();
    job.getDecisionBuilder().getVideoBuilder().setStreamIndex(3);
    job.getDecisionBuilder()
        .getAudioRenditionsBuilder()
        .putRenditionsByStreamIndex(5, copied("opus"))
        .putRenditionsByStreamIndex(1, copied("aac"))
        .setDefaultTrackStreamIndex(1);

    var plan = WorkerVariantJobMapper.renditionReadPlan(job.build());

    assertThat(plan.usedStreams()).containsExactly(1, 3, 5);
    assertThat(plan.decisions().keySet()).containsExactly(1, 5);
    assertThat(plan.decisions().get(1).codec()).isEqualTo("aac");
    assertThat(plan.decisions().get(5).codec()).isEqualTo("opus");
    assertThat(plan.copiedDefaultForEncodes()).isEmpty();
    assertThat(plan.copiedOpus()).containsExactly(5);
    assertThatThrownBy(plan.decisions()::clear).isInstanceOf(UnsupportedOperationException.class);
    assertThatThrownBy(plan.usedStreams()::clear).isInstanceOf(UnsupportedOperationException.class);
  }

  @Test
  @DisplayName(
      "Should select the copied default and the encoded tracks when a video holds its last frame")
  void shouldSelectTheCopiedDefaultAndTheEncodedTracksWhenAVideoHoldsItsLastFrame() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE);
    job.getDecisionBuilder().getVideoBuilder().setHoldLastFrameToAdvertisedEnd(true);
    job.getDecisionBuilder()
        .getAudioRenditionsBuilder()
        .putRenditionsByStreamIndex(6, encoded("flac"))
        .putRenditionsByStreamIndex(3, copied("eac3"))
        .putRenditionsByStreamIndex(2, encoded("aac"))
        .putRenditionsByStreamIndex(1, copied("opus"))
        .setDefaultTrackStreamIndex(3);

    var plan = WorkerVariantJobMapper.renditionReadPlan(job.build());

    assertThat(plan.copiedDefaultForEncodes()).contains(3);
    assertThat(plan.copiedOpus()).containsExactly(1);
    assertThat(plan.heldEncodes()).containsExactly(2, 6);
    assertThat(plan.flacEncodes()).containsExactly(6);
  }

  @ParameterizedTest
  @CsvSource({
    "TRANSCODE_MODE_REMUX, 1, 2",
    "TRANSCODE_MODE_REMUX, -1, -1",
    "TRANSCODE_MODE_AUDIO_TRANSCODE, 1, 1"
  })
  @DisplayName("Should reject the read when the default track, stream index or mode is invalid")
  void shouldRejectTheReadWhenTheDefaultTrackStreamIndexOrModeIsInvalid(
      TranscodeMode mode, int stream, int defaultTrack) {
    var job = variantJobBuilder(mode);
    job.getDecisionBuilder()
        .getAudioRenditionsBuilder()
        .putRenditionsByStreamIndex(stream, copied("aac"))
        .setDefaultTrackStreamIndex(defaultTrack);
    var invalid = job.build();

    assertThatThrownBy(() -> WorkerVariantJobMapper.renditionReadPlan(invalid))
        .isInstanceOf(InvalidJobSpecificationException.class);
  }

  private static AudioRendition encoded(String codec) {
    return AudioRendition.newBuilder()
        .setDecision(
            AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_TRANSCODE).setCodec(codec))
        .build();
  }

  private static AudioRendition copied(String codec) {
    return AudioRendition.newBuilder()
        .setDecision(AudioDecision.newBuilder().setMode(AudioMode.AUDIO_MODE_COPY).setCodec(codec))
        .build();
  }
}

package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("UnitTest")
@DisplayName("Transcode Request Tests")
class TranscodeRequestTest {

  private static TranscodeRequest.TranscodeRequestBuilder request(TranscodeMode mode) {
    return TranscodeRequest.builder()
        .sessionId(UUID.randomUUID())
        .sourcePath(Path.of("/media/movie.mkv"))
        .transcodeDecision(
            TranscodeDecision.builder()
                .transcodeMode(mode)
                .videoDecision(VideoDecisionFixtures.forMode(mode))
                .build());
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"VIDEO_TRANSCODE", "FULL_TRANSCODE"})
  @DisplayName("Should reject the request when a video encode has no encoder preset")
  void shouldRejectRequestWhenVideoEncodeHasNoEncoderPreset(TranscodeMode mode) {
    var request = request(mode);

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("encoder preset");
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName("Should accept the request when a video copy has no encoder preset")
  void shouldAcceptRequestWhenVideoCopyHasNoEncoderPreset(TranscodeMode mode) {
    var request = request(mode).build();

    assertThat(request.transcodeDecision().transcodeMode()).isEqualTo(mode);
  }

  @ParameterizedTest
  @EnumSource(
      value = TranscodeMode.class,
      names = {"REMUX", "AUDIO_TRANSCODE"})
  @DisplayName(
      "Should reject the request when a job whose mode copies the video burns in a subtitle")
  void shouldRejectTheRequestWhenAJobWhoseModeCopiesTheVideoBurnsInASubtitle(TranscodeMode mode) {
    var burningIn =
        VideoDecisionFixtures.encodeBuilder()
            .burnedInSubtitle(Optional.of(new BurnedInSubtitle(3)))
            .build();
    var request =
        request(mode)
            .transcodeDecision(
                TranscodeDecision.builder().transcodeMode(mode).videoDecision(burningIn).build());

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("Burning in a subtitle");
  }

  @Test
  @DisplayName("Should carry no seek position when the request is built without one")
  void shouldCarryNoSeekPositionWhenTheRequestIsBuiltWithoutOne() {
    var request = request(TranscodeMode.REMUX).build();

    assertThat(request.seekPosition()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should reject the request when an encode holds the last frame without an advertised end")
  void shouldRejectTheRequestWhenAnEncodeHoldsTheLastFrameWithoutAnAdvertisedEnd() {
    var request =
        request(TranscodeMode.FULL_TRANSCODE)
            .encoderPreset(EncoderPreset.FASTER)
            .transcodeDecision(
                TranscodeDecision.builder()
                    .transcodeMode(TranscodeMode.FULL_TRANSCODE)
                    .videoDecision(
                        VideoDecisionFixtures.encodeBuilder()
                            .holdsLastFrameToAdvertisedEnd(true)
                            .build())
                    .build());

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("advertised end");
  }

  @Test
  @DisplayName(
      "Should reject the request when its audio pads with silence without an advertised end")
  void shouldRejectTheRequestWhenItsAudioPadsWithSilenceWithoutAnAdvertisedEnd() {
    var request =
        request(TranscodeMode.AUDIO_TRANSCODE)
            .transcodeDecision(
                TranscodeDecision.builder()
                    .transcodeMode(TranscodeMode.AUDIO_TRANSCODE)
                    .videoDecision(VideoDecisionFixtures.forMode(TranscodeMode.AUDIO_TRANSCODE))
                    .audioDecision(
                        AudioDecision.builder()
                            .mode(AudioMode.TRANSCODE)
                            .codec("aac")
                            .padsWithSilenceToAdvertisedEnd(true)
                            .build())
                    .build());

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("advertised end");
  }

  @Test
  @DisplayName(
      "Should reject the request when a rendition pads with silence without an advertised end")
  void shouldRejectTheRequestWhenARenditionPadsWithSilenceWithoutAnAdvertisedEnd() {
    var padded = stereoAac().padsWithSilenceToAdvertisedEnd(true).build();
    var request =
        request(TranscodeMode.FULL_TRANSCODE)
            .encoderPreset(EncoderPreset.FASTER)
            .transcodeDecision(
                renditionDecision(VideoDecisionFixtures.forMode(TranscodeMode.FULL_TRANSCODE))
                    .audioRenditions(Optional.of(renditionsOf(copiedAc3(), padded)))
                    .build());

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("advertised end");
  }

  @Test
  @DisplayName(
      "Should reject the request when an encode that holds its last frame encodes a rendition")
  void shouldRejectTheRequestWhenAnEncodeThatHoldsItsLastFrameEncodesARendition() {
    var request =
        heldEncode()
            .transcodeDecision(
                renditionDecision(heldVideo())
                    .audioRenditions(Optional.of(renditionsOf(copiedAc3(), stereoAac().build())))
                    .build());

    assertThatIllegalArgumentException()
        .isThrownBy(request::build)
        .withMessageContaining("copied audio renditions only");
  }

  @Test
  @DisplayName(
      "Should accept the request when an encode that holds its last frame copies every rendition")
  void shouldAcceptTheRequestWhenAnEncodeThatHoldsItsLastFrameCopiesEveryRendition() {
    var request =
        heldEncode()
            .transcodeDecision(
                renditionDecision(heldVideo())
                    .audioRenditions(Optional.of(renditionsOf(copiedAc3(), copiedAc3())))
                    .build())
            .build();

    assertThat(request.transcodeDecision().renditions()).hasSize(2);
  }

  private static TranscodeRequest.TranscodeRequestBuilder heldEncode() {
    return request(TranscodeMode.FULL_TRANSCODE)
        .encoderPreset(EncoderPreset.FASTER)
        .advertisedEnd(Optional.of(Duration.ofSeconds(60)));
  }

  private static VideoDecision heldVideo() {
    return VideoDecisionFixtures.encodeBuilder().holdsLastFrameToAdvertisedEnd(true).build();
  }

  private static TranscodeDecision.TranscodeDecisionBuilder renditionDecision(VideoDecision video) {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.FULL_TRANSCODE)
        .videoDecision(video);
  }

  // Renditions of streams 1 and 2, whose default track is stream 1.
  private static AudioRenditions renditionsOf(AudioDecision first, AudioDecision second) {
    return AudioRenditions.builder()
        .rendition(AudioRendition.builder().streamIndex(1).decision(first).build())
        .rendition(AudioRendition.builder().streamIndex(2).decision(second).build())
        .defaultTrackStreamIndex(1)
        .build();
  }

  private static AudioDecision copiedAc3() {
    return AudioDecision.builder().mode(AudioMode.COPY).codec("ac3").channels(6).build();
  }

  private static AudioDecision.AudioDecisionBuilder stereoAac() {
    return AudioDecision.builder().mode(AudioMode.TRANSCODE).codec("aac").channels(2);
  }

  @Test
  @DisplayName("Should carry no advertised end when the request is built without one")
  void shouldCarryNoAdvertisedEndWhenTheRequestIsBuiltWithoutOne() {
    var request = request(TranscodeMode.REMUX).build();

    assertThat(request.advertisedEnd()).isEmpty();
  }

  @Test
  @DisplayName("Should reject the request when its seek position is null")
  void shouldRejectTheRequestWhenItsSeekPositionIsNull() {
    var builder = request(TranscodeMode.REMUX);

    assertThatNullPointerException()
        .isThrownBy(() -> builder.seekPosition(null))
        .withMessageContaining("seekPosition");
  }

  @Test
  @DisplayName(
      "Should keep the stored seek position beside the keyframe search time when an encode from a"
          + " later segment carries both")
  void shouldKeepTheStoredSeekPositionBesideTheKeyframeSearchTimeWhenAnEncodeCarriesBoth() {
    var request =
        request(TranscodeMode.FULL_TRANSCODE)
            .encoderPreset(EncoderPreset.FASTER)
            .startSequenceNumber(3)
            .seekPosition(Optional.of(Duration.ofSeconds(16)))
            .readFromLastKeyframePresentingAtOrBefore(Optional.of(Duration.ofMillis(17_500)))
            .build();

    assertThat(request.seekPosition()).contains(Duration.ofSeconds(16));
    assertThat(request.readFromLastKeyframePresentingAtOrBefore())
        .contains(Duration.ofMillis(17_500));
  }
}

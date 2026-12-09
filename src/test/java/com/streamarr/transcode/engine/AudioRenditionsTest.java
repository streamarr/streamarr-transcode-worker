package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Audio Renditions Tests")
class AudioRenditionsTest {

  @Test
  @DisplayName(
      "Should list the renditions in ascending stream index when they are built in another order")
  void shouldListTheRenditionsInAscendingStreamIndexWhenTheyAreBuiltInAnotherOrder() {
    var renditions =
        AudioRenditions.builder()
            .rendition(copyOf(5))
            .rendition(copyOf(1))
            .rendition(copyOf(3))
            .defaultTrackStreamIndex(3)
            .build();

    assertThat(renditions.streamIndexes()).containsExactly(1, 3, 5);
    assertThat(renditions.renditions())
        .extracting(AudioRendition::streamIndex)
        .containsExactly(1, 3, 5);
  }

  @Test
  @DisplayName("Should refuse the renditions when the job names none")
  void shouldRefuseTheRenditionsWhenTheJobNamesNone() {
    var renditions = AudioRenditions.builder().defaultTrackStreamIndex(1);

    assertThatIllegalArgumentException()
        .isThrownBy(renditions::build)
        .withMessageContaining("at least one");
  }

  @Test
  @DisplayName("Should refuse the renditions when two of them name the same source stream")
  void shouldRefuseTheRenditionsWhenTwoOfThemNameTheSameSourceStream() {
    var renditions =
        AudioRenditions.builder()
            .rendition(copyOf(2))
            .rendition(copyOf(2))
            .defaultTrackStreamIndex(2);

    assertThatIllegalArgumentException()
        .isThrownBy(renditions::build)
        .withMessageContaining("[2, 2]");
  }

  @Test
  @DisplayName("Should refuse the renditions when the default track's stream is none of theirs")
  void shouldRefuseTheRenditionsWhenTheDefaultTracksStreamIsNoneOfTheirs() {
    var renditions =
        AudioRenditions.builder()
            .rendition(copyOf(1))
            .rendition(copyOf(2))
            .defaultTrackStreamIndex(3);

    assertThatIllegalArgumentException()
        .isThrownBy(renditions::build)
        .withMessageContaining("default track's stream 3")
        .withMessageContaining("[1, 2]");
  }

  @Test
  @DisplayName(
      "Should name the rendition's own stream in its decision when the decision was built with"
          + " another stream or none")
  void shouldNameTheRenditionsOwnStreamInItsDecisionWhenTheDecisionWasBuiltWithAnother() {
    var other = copy().streamIndex(OptionalInt.of(9)).build();

    var renditions =
        List.of(
            AudioRendition.builder().streamIndex(4).decision(other).build(),
            AudioRendition.builder().streamIndex(6).decision(copy().build()).build());

    assertThat(renditions)
        .extracting(rendition -> rendition.decision().sourceStreamSpecifier())
        .containsExactly("4", "6");
  }

  @Test
  @DisplayName("Should refuse a rendition when its decision carries no audio")
  void shouldRefuseARenditionWhenItsDecisionCarriesNoAudio() {
    var rendition =
        AudioRendition.builder()
            .streamIndex(1)
            .decision(AudioDecision.builder().mode(AudioMode.NONE).build());

    assertThatIllegalArgumentException()
        .isThrownBy(rendition::build)
        .withMessageContaining("Rendition 1 copies or encodes its stream");
  }

  @Test
  @DisplayName("Should refuse a rendition when it names a negative source stream")
  void shouldRefuseARenditionWhenItNamesANegativeSourceStream() {
    var rendition = AudioRendition.builder().streamIndex(-1).decision(copy().build());

    assertThatIllegalArgumentException().isThrownBy(rendition::build).withMessageContaining("-1");
  }

  @Test
  @DisplayName(
      "Should refuse a rendition that encodes in a named layout when it carries no facts of its"
          + " stream")
  void shouldRefuseARenditionThatEncodesInANamedLayoutWhenItCarriesNoFactsOfItsStream() {
    var rendition = AudioRendition.builder().streamIndex(2).decision(stereoAac());

    assertThatIllegalArgumentException()
        .isThrownBy(rendition::build)
        .withMessageContaining("Rendition 2 encodes in a named layout");
  }

  @Test
  @DisplayName("Should refuse a stream time when a part of its time base is not positive")
  void shouldRefuseAStreamTimeWhenAPartOfItsTimeBaseIsNotPositive() {
    assertThatIllegalArgumentException().isThrownBy(() -> new StreamTime(0, 1, 0));
    assertThatIllegalArgumentException().isThrownBy(() -> new StreamTime(0, 0, 1000));
  }

  @Test
  @DisplayName("Should report that a rendition encodes only when its decision encodes")
  void shouldReportThatARenditionEncodesOnlyWhenItsDecisionEncodes() {
    var source = SourceAudio.builder().codec("ac3").channels(6).build();
    var encoded =
        AudioRendition.builder()
            .streamIndex(2)
            .decision(stereoAac())
            .sourceAudio(Optional.of(source))
            .build();

    assertThat(encoded.encodes()).isTrue();
    assertThat(copyOf(1).encodes()).isFalse();
  }

  @Test
  @DisplayName(
      "Should carry no audio in the variant's own decision when the decision names renditions")
  void shouldCarryNoAudioInTheVariantsOwnDecisionWhenTheDecisionNamesRenditions() {
    var decision = decision().audioRenditions(Optional.of(oneCopy())).build();

    assertThat(decision.audioDecision().mode()).isEqualTo(AudioMode.NONE);
    assertThat(decision.renditions()).extracting(AudioRendition::streamIndex).containsExactly(1);
  }

  @Test
  @DisplayName("Should list no rendition when the variant's segments carry the audio")
  void shouldListNoRenditionWhenTheVariantsSegmentsCarryTheAudio() {
    var decision = decision().audioDecision(copy().build()).build();

    assertThat(decision.renditions()).isEmpty();
    assertThat(decision.audioDecision().mode()).isEqualTo(AudioMode.COPY);
  }

  @Test
  @DisplayName(
      "Should refuse a decision when it carries audio in the variant's segments and names"
          + " renditions")
  void shouldRefuseADecisionWhenItCarriesAudioInTheVariantsSegmentsAndNamesRenditions() {
    var decision = decision().audioDecision(copy().build()).audioRenditions(Optional.of(oneCopy()));

    assertThatIllegalArgumentException()
        .isThrownBy(decision::build)
        .withMessageContaining("not both");
  }

  @Test
  @DisplayName(
      "Should refuse a rendition that encodes FLAC when it carries no sample rate of its stream")
  void shouldRefuseARenditionThatEncodesFlacWhenItCarriesNoSampleRateOfItsStream() {
    var withoutFacts = AudioRendition.builder().streamIndex(2).decision(flacToTwoChannels());
    var withoutARate =
        AudioRendition.builder()
            .streamIndex(2)
            .decision(flacToTwoChannels())
            .sourceAudio(Optional.of(SourceAudio.builder().codec("aac").channels(0).build()));

    assertThatIllegalArgumentException()
        .isThrownBy(withoutFacts::build)
        .withMessageContaining("Rendition 2 encodes FLAC");
    assertThatIllegalArgumentException()
        .isThrownBy(withoutARate::build)
        .withMessageContaining("Rendition 2 encodes FLAC");
  }

  @Test
  @DisplayName(
      "Should accept a rendition without facts of its stream when it copies FLAC or encodes"
          + " another codec to a channel count")
  void shouldAcceptARenditionWithoutFactsOfItsStreamWhenItCopiesFlacOrEncodesAnotherCodec() {
    var flacCopy = AudioDecision.builder().mode(AudioMode.COPY).codec("flac").channels(2).build();
    var aacToTwoChannels = flacToTwoChannels().toBuilder().codec("aac").build();

    var copied = AudioRendition.builder().streamIndex(2).decision(flacCopy).build();
    var encoded = AudioRendition.builder().streamIndex(3).decision(aacToTwoChannels).build();

    assertThat(copied.sourceAudio()).isEmpty();
    assertThat(encoded.sourceAudio()).isEmpty();
  }

  private static TranscodeDecision.TranscodeDecisionBuilder decision() {
    return TranscodeDecision.builder()
        .transcodeMode(TranscodeMode.REMUX)
        .videoDecision(VideoDecisionFixtures.forMode(TranscodeMode.REMUX));
  }

  private static AudioRenditions oneCopy() {
    return AudioRenditions.builder().rendition(copyOf(1)).defaultTrackStreamIndex(1).build();
  }

  private static AudioRendition copyOf(int streamIndex) {
    return AudioRendition.builder().streamIndex(streamIndex).decision(copy().build()).build();
  }

  private static AudioDecision.AudioDecisionBuilder copy() {
    return AudioDecision.builder().mode(AudioMode.COPY).codec("ac3").channels(6);
  }

  // A FLAC encode to two channels that names no layout.
  private static AudioDecision flacToTwoChannels() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("flac")
        .channels(2)
        .bitrate(128_000L)
        .build();
  }

  private static AudioDecision stereoAac() {
    return AudioDecision.builder()
        .mode(AudioMode.TRANSCODE)
        .codec("aac")
        .channels(2)
        .bitrate(192_000)
        .channelLayout(Optional.of(SpeakerLayout.named("stereo")))
        .build();
  }
}

package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import java.time.Duration;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@DisplayName("Source Stream Observation Tests")
class SourceStreamObservationTest {

  // FFmpeg's stream mapping for a command whose fragmented MP4 is output 0 and whose framecrc of
  // the source's streams is output 1, for a source whose video is stream 2 and audio stream 1.
  private static final String MAPPING =
      """
      Stream mapping:
        Stream #0:2 -> #0:0 (h264 (native) -> h264 (libx264))
        Stream #0:1 -> #0:1 (aac (native) -> aac (native))
        Stream #0:2 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
      """;

  private static final String HEADER =
      """
      #software: Lavf62.3.100
      #tb 0: 1/1000
      #media_type 0: video
      #codec_id 0: h264
      #dimensions 0: 64x36
      #sar 0: 1/1
      #tb 1: 1/48000
      #media_type 1: audio
      #codec_id 1: aac
      #sample_rate 1: 48000
      #channel_layout_name 1: stereo
      """;

  // The mapping of a command that copies the video and encodes the audio, whose framecrc copies
  // both streams and decodes the audio as its third stream.
  private static final String DECODED_AUDIO_MAPPING =
      """
      Stream mapping:
        Stream #0:0 -> #0:0 (copy)
        Stream #0:1 -> #0:1 (opus (native) -> aac (native))
        Stream #0:0 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
        Stream #0:1 -> #1:2 (opus (native) -> pcm_f32le (native))
      """;

  private static final String DECODED_AUDIO_HEADER =
      """
      #tb 0: 1/1000
      #tb 1: 1/1000
      #tb 2: 1/48000
      """;

  // The mapping of a command with audio renditions that encodes the rendition of stream 1 and
  // copies the rendition of stream 2: its framecrc carries the decoded samples of the first and
  // the packets of the second.
  private static final String RENDITIONS_MAPPING =
      """
      Stream mapping:
        Stream #0:0 -> #0:0 (copy)
        Stream #1:1 -> #0:1 (ac3 (native) -> aac (native))
        Stream #1:2 -> #0:2 (copy)
        Stream #0:0 -> #1:0 (copy)
        Stream #1:1 -> #1:1 (ac3 (native) -> pcm_f32le (native))
        Stream #1:2 -> #1:2 (copy)
      """;

  private static final String RENDITIONS_HEADER =
      """
      #tb 0: 1/1000
      #tb 1: 1/48000
      #tb 2: 1/1000
      """;

  // The mapping of a command with audio renditions, whose framecrc copies the video and seven
  // audio streams and decodes four of them: twelve streams, so two carry an index of two digits.
  private static final String TWELVE_STREAM_MAPPING =
      """
      Stream mapping:
        Stream #0:0 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
        Stream #0:2 -> #1:2 (copy)
        Stream #0:3 -> #1:3 (copy)
        Stream #0:4 -> #1:4 (copy)
        Stream #0:5 -> #1:5 (copy)
        Stream #0:6 -> #1:6 (copy)
        Stream #0:7 -> #1:7 (copy)
        Stream #0:2 -> #1:8 (aac (native) -> pcm_f32le (native))
        Stream #0:4 -> #1:9 (aac (native) -> pcm_f32le (native))
        Stream #0:6 -> #1:10 (aac (native) -> pcm_f32le (native))
        Stream #0:7 -> #1:11 (aac (native) -> pcm_f32le (native))
      """;

  private static final String TWELVE_STREAM_HEADER =
      """
      #tb 0: 1/1000
      #tb 1: 1/1000
      #tb 2: 1/1000
      #tb 3: 1/1000
      #tb 4: 1/1000
      #tb 5: 1/1000
      #tb 6: 1/1000
      #tb 7: 1/1000
      #tb 8: 1/48000
      #tb 9: 1/48000
      #tb 10: 1/48000
      #tb 11: 1/48000
      """;

  // The video's first packet, and the first packet of source stream 6 with its decoded samples,
  // which end before the packet does.
  private static final String TWELVE_STREAM_RECORDS =
      """
      0,          0,          0,       40,     1000, 0x0a1b2c3d
      6,          0,          0,       64,      163, 0x0a1b2c3d
      10,          0,          0,     1024,     4096, 0x0a1b2c3d
      10,       1024,       1024,     1024,     4096, 0x0a1b2c3d
      """;

  private static final TimeBase SAMPLES_AT_48_KHZ = new TimeBase(1, 48_000);

  private final SourceStreamObservation observation = new SourceStreamObservation();

  @Test
  @DisplayName(
      "Should observe each copied stream's source index, last start, end and last keyframe when the"
          + " framecrc's packets arrive in decode order")
  void shouldObserveEachCopiedStreamsLastSampleAndKeyframeWhenPacketsArriveInDecodeOrder() {
    readAll(
        MAPPING
            + HEADER
            + """
            0,      -40,          0,       40,     1000, 0x0a1b2c3d
            1,        0,          0,     1024,      300, 0x0a1b2c3d
            0,        0,         80,       40,      400, 0x0a1b2c3d, F=0x0
            0,       40,         40,       40,      300, 0x0a1b2c3d, F=0x0
            0,       80,        120,       40,      900, 0x0a1b2c3d
            0,      120,        160,       40,      200, 0x0a1b2c3d, F=0x0
            1,     1024,       1024,      512,      200, 0x0a1b2c3d
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ofMillis(160)))
                .end(MediaTime.of(Duration.ofMillis(200)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(120))))
                .build(),
            ObservedSourceStream.builder()
                .sourceIndex(1)
                .lastStart(new MediaTime(1024, new TimeBase(1, 48_000)))
                .end(MediaTime.of(Duration.ofNanos(32_000_000)))
                .lastKeyframeStart(Optional.of(new MediaTime(1024, new TimeBase(1, 48_000))))
                .build());
  }

  @Test
  @DisplayName(
      "Should name each stream that the mapping chose, in its order, when the framecrc shows no"
          + " sample of one of them")
  void shouldNameEachStreamThatTheMappingChoseWhenTheFramecrcShowsNoSampleOfOne() {
    readAll(
        MAPPING
            + HEADER
            + """
            0,        0,          0,       40,     1000, 0x0a1b2c3d
            """);

    var chosen = observation.chosenStreams();

    assertThat(chosen.streamIndexes()).containsExactly(2, 1);
    assertThat(chosen.observed()).extracting(ObservedSourceStream::sourceIndex).containsExactly(2);
  }

  @Test
  @DisplayName("Should require a time base for each output when the framecrc maps one source twice")
  void shouldRequireATimeBaseForEachOutputWhenTheFramecrcMapsOneSourceTwice() {
    readAll(DECODED_AUDIO_MAPPING + DECODED_AUDIO_HEADER.replace("#tb 2: 1/48000", "#tb 2: 1/0"));

    assertThat(observation.chosenStreams().hasCompleteTimingHeader()).isFalse();

    readAll(DECODED_AUDIO_MAPPING + DECODED_AUDIO_HEADER);

    assertThat(observation.chosenStreams().hasCompleteTimingHeader()).isTrue();
  }

  // A command that encodes the audio also decodes it to PCM as the framecrc's third stream. The
  // last Opus packet of a Matroska source lasts its whole 20 ms frame, and its DiscardPadding
  // reaches FFmpeg as side data that the decoder applies: 12 of the frame's 960 samples are the
  // source's.
  @Test
  @DisplayName(
      "Should end a stream where its decoded samples end when its decoder discards trailing"
          + " padding that its last packet's duration still covers")
  void shouldEndAStreamWhereItsDecodedSamplesEndWhenItsDecoderDiscardsTrailingPadding() {
    readAll(
        DECODED_AUDIO_MAPPING
            + DECODED_AUDIO_HEADER
            + """
            0,    11958,      11958,       42,      400, 0x0a1b2c3d
            1,    11974,      11974,       20,      384, 0x0a1b2c3d
            2,   574728,     574728,      960,     7680, 0x0a1b2c3d
            1,    11994,      11994,       20,      384, 0x0a1b2c3d, S=1, Skip Samples,       10, 0x044700b7
            2,   575688,     575688,       12,       96, 0x0a1b2c3d
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(0)
                .lastStart(MediaTime.of(Duration.ofMillis(11_958)))
                .end(MediaTime.of(Duration.ofMillis(12_000)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(11_958))))
                .build(),
            ObservedSourceStream.builder()
                .sourceIndex(1)
                .lastStart(new MediaTime(575_688, new TimeBase(1, 48_000)))
                .end(new MediaTime(575_700, new TimeBase(1, 48_000)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(11_994))))
                .build());
  }

  // An MP4 edit list shortens the last packet's duration to the source's samples, but the decoder
  // still writes the packet's whole frame.
  @Test
  @DisplayName(
      "Should end a stream where its packets end when an edit list trims its last packet's"
          + " duration but its decoder writes the whole frame")
  void shouldEndAStreamWhereItsPacketsEndWhenAnEditListTrimsTheLastPacketButNotTheDecoder() {
    readAll(
        DECODED_AUDIO_MAPPING
            + DECODED_AUDIO_HEADER.replace("#tb 1: 1/1000", "#tb 1: 1/48000")
            + """
            1,   575488,     575488,      272,        7, 0x0a1b2c3d
            2,   575488,     575488,     1024,     8192, 0x0a1b2c3d
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(1)
                .lastStart(new MediaTime(575_488, new TimeBase(1, 48_000)))
                .end(MediaTime.of(Duration.ofMillis(11_995)))
                .lastKeyframeStart(Optional.of(new MediaTime(575_488, new TimeBase(1, 48_000))))
                .build());
  }

  @Test
  @DisplayName(
      "Should end a stream where its decoded samples end, in the order of the framecrc's streams,"
          + " when the framecrc carries the stream's decoded samples and none of its packets")
  void shouldEndAStreamWhereItsDecodedSamplesEndWhenTheFramecrcCarriesNoneOfItsPackets() {
    readAll(
        RENDITIONS_MAPPING
            + RENDITIONS_HEADER
            + """
            0,    11958,      11958,       42,      400, 0x0a1b2c3d
            1,   572928,     572928,     1536,    12288, 0x0a1b2c3d
            2,    11936,      11936,       32,      384, 0x0a1b2c3d
            1,   574464,     574464,     1536,    12288, 0x0a1b2c3d
            2,    11968,      11968,       32,      384, 0x0a1b2c3d
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(0)
                .lastStart(MediaTime.of(Duration.ofMillis(11_958)))
                .end(MediaTime.of(Duration.ofMillis(12_000)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(11_958))))
                .build(),
            ObservedSourceStream.builder()
                .sourceIndex(1)
                .lastStart(new MediaTime(574_464, SAMPLES_AT_48_KHZ))
                .end(new MediaTime(576_000, SAMPLES_AT_48_KHZ))
                .lastKeyframeStart(Optional.of(new MediaTime(574_464, SAMPLES_AT_48_KHZ)))
                .build(),
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ofMillis(11_968)))
                .end(MediaTime.of(Duration.ofMillis(12_000)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(11_968))))
                .build());
  }

  // An MP4 edit list that ends the video before its last samples makes the demuxer flag those
  // samples' packets for discarding (AV_PKT_FLAG_DISCARD, 0x4): no decoder presents them.
  @Test
  @DisplayName(
      "Should leave packets flagged for discarding out of a stream's last start, end and last"
          + " keyframe when the framecrc copies packets that an edit list cuts away")
  void shouldLeaveDiscardedPacketsOutWhenTheFramecrcCopiesPacketsThatAnEditListCutsAway() {
    readAll(
        MAPPING
            + HEADER
            + """
            0,        0,          0,       40,     1000, 0x0a1b2c3d
            0,       40,         40,       40,      300, 0x0a1b2c3d, F=0x0
            0,       80,         80,       40,      300, 0x0a1b2c3d, F=0x4
            0,      120,        120,       40,      900, 0x0a1b2c3d, F=0x5
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ofMillis(40)))
                .end(MediaTime.of(Duration.ofMillis(80)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ZERO)))
                .build());
  }

  // A metadata tag's name can hold line breaks, which FFmpeg prints unchanged, so the input's
  // metadata can print the stream mapping's header before the real one.
  @Test
  @DisplayName(
      "Should keep nothing it read before FFmpeg's last stream mapping header when the input's"
          + " metadata prints that header itself")
  void shouldKeepNothingReadBeforeTheLastStreamMappingHeaderWhenTheMetadataPrintsThatHeader() {
    var metadata =
        """
        Input #0, mov,mp4,m4a,3gp,3g2,mj2, from '/media/source.mp4':
          Metadata:
            x
        Stream mapping:
          Stream #0:4 -> #1:2 (copy)
        #tb 2: 1/1
        2,     9999,       9999,        1,      100, 0x0a1b2c3d
        0, 999999999, 999999999, 1, 1000, 0x0a1b2c3d
        """;

    readAll(
        metadata + MAPPING + HEADER + "0,        0,          0,       40,     1000, 0x0a1b2c3d\n");

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ZERO))
                .end(MediaTime.of(Duration.ofMillis(40)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ZERO)))
                .build());
  }

  // The encode of a Dolby Vision profile 5 source's copy reads the copy's video as input 0 and the
  // source as input 1.
  @Test
  @DisplayName(
      "Should observe each copied stream's source index when the framecrc copies the streams of the"
          + " FFmpeg's second input")
  void shouldObserveEachCopiedStreamsSourceIndexWhenTheFramecrcCopiesTheStreamsOfTheSecondInput() {
    readAll(
        """
        Stream mapping:
          Stream #0:0 -> #0:0 (hevc (native) -> h264 (libx264))
          Stream #1:1 -> #0:1 (aac (native) -> aac (native))
          Stream #1:2 -> #1:0 (copy)
          Stream #1:1 -> #1:1 (copy)
        """
            + HEADER
            + """
            0,        0,          0,       40,     1000, 0x0a1b2c3d
            1,        0,          0,     1024,      300, 0x0a1b2c3d
            """);

    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex)
        .containsExactly(2, 1);
  }

  @Test
  @DisplayName(
      "Should observe a record when part of a log line precedes it on the same line of the error"
          + " output")
  void shouldObserveARecordWhenPartOfALogLinePrecedesItOnTheSameLine() {
    readAll(MAPPING + HEADER + "0,        0,          0,       40,     1000, 0x0a1b2c3d\n");

    var diverted =
        observation.tryRead(
            "frame=   12 fps=0.0 q=21.0 size=     5KiB elapsed=0:00:00.50    0,       40,"
                + "         40,       40,      300, 0x0a1b2c3d, F=0x0");

    assertThat(diverted).isTrue();
    assertThat(observation.streams())
        .singleElement()
        .extracting(ObservedSourceStream::end)
        .isEqualTo(MediaTime.of(Duration.ofMillis(80)));
  }

  @Test
  @DisplayName(
      "Should read the record's stream index as the one digit before its first comma when a log"
          + " line that ends in digits runs into it")
  void shouldReadTheStreamIndexAsTheDigitBeforeTheFirstCommaWhenALogLineEndingInDigitsRunsIn() {
    readAll(MAPPING + HEADER);

    observation.tryRead(
        "    encoder         : Lavf62.3.1000,      771,        813,       41,  300, 0x0a1b2c3d");

    assertThat(observation.streams())
        .singleElement()
        .satisfies(
            stream -> {
              assertThat(stream.sourceIndex()).isEqualTo(2);
              assertThat(stream.end()).isEqualTo(MediaTime.of(Duration.ofMillis(854)));
            });
  }

  @Test
  @DisplayName(
      "Should read a record's stream index of two digits when the framecrc holds more than ten"
          + " streams and the record starts its line")
  void shouldReadAStreamIndexOfTwoDigitsWhenTheFramecrcHoldsMoreThanTenStreams() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);

    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex, ObservedSourceStream::end)
        .containsExactly(
            tuple(0, MediaTime.of(Duration.ofMillis(40))),
            tuple(6, new MediaTime(2_048, SAMPLES_AT_48_KHZ)));
  }

  // FFmpeg's log writes a line's prefix apart from its message, so a record can follow the prefix.
  @Test
  @DisplayName(
      "Should read every digit of a record's stream index when the record follows the prefix of a"
          + " log line")
  void shouldReadEveryDigitOfARecordsStreamIndexWhenTheRecordFollowsThePrefixOfALogLine() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);
    observation.tryRead("6,         64,         64,       64,      163, 0x0a1b2c3d");

    var diverted =
        observation.tryRead(
            "[aac @ 0x55d0c1a2b3c0] 10,       2048,       2048,     1024,     4096, 0x0a1b2c3d");

    assertThat(diverted).isTrue();
    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex, ObservedSourceStream::end)
        .containsExactly(
            tuple(0, MediaTime.of(Duration.ofMillis(40))),
            tuple(6, new MediaTime(3_072, SAMPLES_AT_48_KHZ)));
  }

  // FFmpeg's own log prints "Stream #0:1" as one part of a line. A record of stream 0 that follows
  // it reads as the record of stream 10 does after a part that ends in a colon.
  @Test
  @DisplayName(
      "Should count a record for no stream when a log line runs into it and the two digits before"
          + " its first comma also name a stream")
  void shouldCountARecordForNoStreamWhenALogLineRunsIntoItAndItsLastTwoDigitsAlsoNameAStream() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);

    var diverted =
        observation.tryRead("  Stream #0:10,     5000,       5000,       40,     1000, 0x0a1b2c3d");

    assertThat(diverted).isTrue();
    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex, ObservedSourceStream::end)
        .containsExactly(
            tuple(0, MediaTime.of(Duration.ofMillis(40))),
            tuple(6, new MediaTime(2_048, SAMPLES_AT_48_KHZ)));
  }

  // The record's digits name output stream 10, which decodes source stream 6, and output stream 0.
  @Test
  @DisplayName(
      "Should show the source stream of each stream that a record names as possibly shown when a"
          + " log line runs into the record and its digits name more than one stream")
  void shouldShowEachStreamThatARecordNamesAsPossiblyShownWhenALogLineLeavesItsStreamUnclear() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);

    observation.tryRead("  Stream #0:10,     5000,       5000,       40,     1000, 0x0a1b2c3d");

    assertThat(observation.chosenStreams().possiblyShown()).containsExactlyInAnyOrder(0, 6);
  }

  @Test
  @DisplayName(
      "Should show no stream as possibly shown when a stream mapping follows a record whose stream"
          + " a log line leaves unclear")
  void shouldShowNoStreamAsPossiblyShownWhenAStreamMappingFollowsAnUnclearRecord() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);
    observation.tryRead("  Stream #0:10,     5000,       5000,       40,     1000, 0x0a1b2c3d");

    readAll(TWELVE_STREAM_MAPPING);

    assertThat(observation.chosenStreams().possiblyShown()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should read a record's stream index of three digits when the framecrc holds more than a"
          + " hundred streams and the record starts its line")
  void shouldReadAStreamIndexOfThreeDigitsWhenTheFramecrcHoldsMoreThanAHundredStreams() {
    readAll(copiedStreams(121));

    observation.tryRead("100,       5000,       5000,       40,     1000, 0x0a1b2c3d");

    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex, ObservedSourceStream::end)
        .containsExactly(tuple(100, MediaTime.of(Duration.ofMillis(5_040))));
  }

  // In a framecrc of more than a hundred streams, "105" after "Stream #0:" can be a record of
  // stream 105, or of stream 5 after "Stream #0:10".
  @Test
  @DisplayName(
      "Should count a record for no stream when a log line runs into it and its index's last digit"
          + " and its last three digits each name a stream")
  void shouldCountARecordForNoStreamWhenItsLastDigitAndItsLastThreeDigitsEachNameAStream() {
    readAll(copiedStreams(121));

    var diverted =
        observation.tryRead(
            "  Stream #0:105,     5000,       5000,       40,     1000, 0x0a1b2c3d");

    assertThat(diverted).isTrue();
    assertThat(observation.streams()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should read the record's stream index as the one digit before its first comma when a log"
          + " line runs into it and the two digits there name no stream")
  void shouldReadTheOneDigitBeforeTheFirstCommaWhenTheTwoDigitsThereNameNoStream() {
    readAll(TWELVE_STREAM_MAPPING + TWELVE_STREAM_HEADER + TWELVE_STREAM_RECORDS);

    observation.tryRead(
        "    encoder         : Lavf62.3.1000,       40,         40,       40,      300, 0x0a1b2c3d");
    observation.tryRead(
        "      cpb: bitrate max/min/avg: 0/0/0 buffer size: 0 vbv_delay: 170,       80,"
            + "         80,       40,      300, 0x0a1b2c3d");

    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex, ObservedSourceStream::end)
        .containsExactly(
            tuple(0, MediaTime.of(Duration.ofMillis(120))),
            tuple(6, new MediaTime(2_048, SAMPLES_AT_48_KHZ)));
  }

  @Test
  @DisplayName(
      "Should read the record's stream index as the one digit before its first comma when the"
          + " digits that start its line name no stream")
  void shouldReadTheOneDigitBeforeTheFirstCommaWhenTheDigitsThatStartItsLineNameNoStream() {
    readAll(MAPPING + HEADER);

    observation.tryRead("41,      771,        813,       41,      300, 0x0a1b2c3d");

    assertThat(observation.streams())
        .singleElement()
        .satisfies(
            stream -> {
              assertThat(stream.sourceIndex()).isEqualTo(1);
              assertThat(stream.end()).isEqualTo(new MediaTime(854, SAMPLES_AT_48_KHZ));
            });
  }

  // Raw H.264 and HEVC streams carry decode times alone.
  @Test
  @DisplayName(
      "Should place a packet at its decode time when it carries no presentation time, and skip it"
          + " when it carries neither")
  void shouldPlaceAPacketAtItsDecodeTimeWhenItCarriesNoPresentationTime() {
    readAll(
        MAPPING
            + HEADER
            + """
            0,      120, -9223372036854775808,       40,     1000, 0x0a1b2c3d
            0, -9223372036854775808, -9223372036854775808,       40,      300, 0x0a1b2c3d, F=0x0
            """);

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ofMillis(120)))
                .end(MediaTime.of(Duration.ofMillis(160)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ofMillis(120))))
                .build());
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Stream mapping:",
        "  Stream #0:2 -> #1:0 (copy)",
        "[mp4 @ 0x7f8] Starting second pass: moving the moov atom to the beginning of the file",
        "frame=   12 fps=0.0 q=21.0 size=     5KiB time=00:00:00.50 bitrate= 81.9kbits/s"
      })
  @DisplayName("Should leave a line in the diagnostics when it carries no part of the framecrc")
  void shouldLeaveALineInTheDiagnosticsWhenItCarriesNoPartOfTheFramecrc(String line) {
    assertThat(observation.tryRead(line)).isFalse();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "#software: Lavf62.3.100",
        "#tb 0: 1/1000",
        "0,        0,          0,       40,     1000, 0x0a1b2c3d",
        "1,     1024,       1024,      512,      200, 0x0a1b2c3d, S=1,        8, 0x00010001"
      })
  @DisplayName("Should keep a line out of the diagnostics when it carries part of the framecrc")
  void shouldKeepALineOutOfTheDiagnosticsWhenItCarriesPartOfTheFramecrc(String line) {
    readAll(MAPPING);

    assertThat(observation.tryRead(line)).isTrue();
  }

  // FFmpeg writes the input's metadata to its error output before the stream mapping, and the
  // framecrc only after it.
  @Test
  @DisplayName(
      "Should read nothing of the framecrc before FFmpeg's stream mapping when the input's"
          + " metadata there carries text shaped like it")
  void shouldReadNothingOfTheFramecrcBeforeTheStreamMappingWhenTheInputsMetadataIsShapedLikeIt() {
    var metadata =
        """
        Input #0, mov,mp4,m4a,3gp,3g2,mj2, from '/media/source.mp4':
          Metadata:
            title           : Sample #tb 2: 1/1
            comment         : 0, 999999999, 999999999, 1, 1000, 0x0a1b2c3d
            album           : Stream #0:4 -> #1:2 (copy)
        #tb 2: 1/1
        2,     9999,       9999,        1,      100, 0x0a1b2c3d
        """;

    readAll(
        metadata + MAPPING + HEADER + "0,        0,          0,       40,     1000, 0x0a1b2c3d\n");

    assertThat(observation.streams())
        .containsExactly(
            ObservedSourceStream.builder()
                .sourceIndex(2)
                .lastStart(MediaTime.of(Duration.ZERO))
                .end(MediaTime.of(Duration.ofMillis(40)))
                .lastKeyframeStart(Optional.of(MediaTime.of(Duration.ZERO)))
                .build());
  }

  @Test
  @DisplayName(
      "Should observe no stream when the mapping names no source for the framecrc's streams, as"
          + " for a command that writes the framecrc to another output")
  void shouldObserveNoStreamWhenTheMappingNamesNoSourceForTheFramecrcsStreams() {
    readAll(
        """
        Stream mapping:
          Stream #0:2 -> #0:0 (copy)
          Stream #0:2 -> #2:0 (copy)
        """
            + HEADER
            + "0,        0,          0,       40,     1000, 0x0a1b2c3d\n");

    assertThat(observation.streams()).isEmpty();
  }

  @Test
  @DisplayName("Should observe no stream when the framecrc names no time base for its packets")
  void shouldObserveNoStreamWhenTheFramecrcNamesNoTimeBaseForItsPackets() {
    readAll(MAPPING + "0,        0,          0,       40,     1000, 0x0a1b2c3d\n");

    assertThat(observation.streams()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should leave a stream out when its packet's time lies beyond what a duration can hold")
  void shouldLeaveAStreamOutWhenItsPacketsTimeLiesBeyondWhatADurationCanHold() {
    readAll(
        MAPPING
            + "#tb 0: 1/1\n#tb 1: 1/48000\n"
            + "0, 9223372036854775000, 9223372036854775000, 1, 1000, 0x0a1b2c3d\n"
            + "1,        0,          0,     1024,      300, 0x0a1b2c3d\n");

    assertThat(observation.streams())
        .extracting(ObservedSourceStream::sourceIndex)
        .containsExactly(1);
  }

  @Test
  @DisplayName("Should observe no keyframe when every packet of a stream carries other flags")
  void shouldObserveNoKeyframeWhenEveryPacketOfAStreamCarriesOtherFlags() {
    readAll(MAPPING + HEADER + "0,        0,          0,       40,     1000, 0x0a1b2c3d, F=0x0\n");

    assertThat(observation.streams())
        .singleElement()
        .extracting(ObservedSourceStream::lastKeyframeStart)
        .isEqualTo(Optional.empty());
  }

  private void readAll(String errorOutput) {
    errorOutput.lines().forEach(observation::tryRead);
  }

  // The stream mapping and time bases of a framecrc that copies this many source streams.
  private static String copiedStreams(int count) {
    var mapping =
        IntStream.range(0, count)
            .mapToObj(stream -> "  Stream #0:%d -> #1:%d (copy)%n".formatted(stream, stream))
            .collect(Collectors.joining());
    var timeBases =
        IntStream.range(0, count)
            .mapToObj("#tb %d: 1/1000%n"::formatted)
            .collect(Collectors.joining());
    return SourceStreamObservation.MAPPING_HEADER + "\n" + mapping + timeBases;
  }
}

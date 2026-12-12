package com.streamarr.transcode.worker;

import static com.streamarr.transcode.fixtures.RemoteWorkerFixtures.SOURCE_NAMESPACE_ID;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.fileContentsProducer;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.processBuilder;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.AudioChannelLayout;
import build.buf.gen.streamarr.transcode.v1.AudioMode;
import build.buf.gen.streamarr.transcode.v1.AudioRendition;
import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.worker.support.SilentFfprobe;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@Timeout(10)
@DisplayName("Source Audio Reader Tests")
class SourceAudioReaderTest {

  @TempDir Path root;

  @Test
  @DisplayName("Should return the stream facts when the job names an audio layout")
  void shouldReturnTheStreamFactsWhenTheJobNamesAnAudioLayout() throws Exception {
    Files.writeString(
        root.resolve("movie.mkv"),
        """
        {"streams":[{"index":1,"codec_type":"audio","codec_name":"aac",
          "channels":2,"channel_layout":"stereo","sample_rate":"44100"}]}
        """);

    var audio = reader().readChosenAudio(stereoJob().build());

    var expected =
        SourceAudio.builder()
            .codec("aac")
            .channels(2)
            .channelLayout(Optional.of("stereo"))
            .sampleRate(OptionalInt.of(44_100))
            .build();
    assertThat(audio).isEqualTo(new ChosenAudio.Read(expected));
  }

  @Test
  @DisplayName("Should return no first sample when a copied rendition has no packets")
  void shouldReturnNoFirstSampleWhenACopiedRenditionHasNoPackets() throws Exception {
    Files.writeString(
        root.resolve("movie.mkv"),
        """
        {"streams":[{"index":1,"codec_type":"audio","time_base":"1/48000","start_pts":0}],
          "packets":[]}
        """);
    var job = variantJobBuilder();
    var copy = AudioRendition.newBuilder().setDecision(job.getDecision().getAudio()).build();
    job.getDecisionBuilder()
        .getAudioRenditionsBuilder()
        .putRenditionsByStreamIndex(1, copy)
        .setDefaultTrackStreamIndex(1);

    var audio = reader().readChosenAudio(job.build());

    assertThat(audio).isEqualTo(new ChosenAudio.RenditionsRead(Map.of(), Map.of()));
  }

  @Test
  @DisplayName("Should use the copied packet and the encoded stream start when the tracks differ")
  void shouldUseTheCopiedPacketAndTheEncodedStreamStartWhenTheTracksDiffer() throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
    var starts =
        """
        {"format":{"format_name":"matroska","start_time":"1.000000"},
         "streams":[{"index":2,"time_base":"1/48000","start_pts":48000},
                    {"index":4,"time_base":"1/1000","start_pts":1250}]}
        """;
    var firstPacket =
        """
        {"streams":[{"codec_type":"audio","time_base":"1/48000"}],"packets":[{"pts":48128}]}
        """;
    var ffprobe =
        new FfprobeExecutor(
            new ObjectMapper(),
            command ->
                processBuilder()
                    .stdout(command.arguments().contains("-select_streams") ? firstPacket : starts)
                    .build());
    var job = stereoJob();
    var encode = job.getDecision().getAudio().toBuilder().clearChannelLayout();
    var copy = variantJobBuilder().getDecision().getAudio();
    job.getDecisionBuilder()
        .getAudioRenditionsBuilder()
        .putRenditionsByStreamIndex(4, AudioRendition.newBuilder().setDecision(encode).build())
        .putRenditionsByStreamIndex(2, AudioRendition.newBuilder().setDecision(copy).build())
        .setDefaultTrackStreamIndex(2);
    var reader = new SourceAudioReader(sources(), ffprobe, Duration.ofSeconds(5));

    var audio = reader.readChosenAudio(job.build());

    assertThat(audio)
        .isEqualTo(
            new ChosenAudio.RenditionsRead(
                Map.of(),
                Map.of(2, new StreamTime(128, 1, 48_000), 4, new StreamTime(250, 1, 1000))));
  }

  @Test
  @DisplayName("Should fail on the missing source first when the renditions are also invalid")
  void shouldFailOnTheMissingSourceFirstWhenTheRenditionsAreAlsoInvalid() {
    var job = variantJobBuilder();
    job.getDecisionBuilder().getAudioRenditionsBuilder().setDefaultTrackStreamIndex(1);

    assertThat(reader().readChosenAudio(job.build()))
        .isInstanceOfSatisfying(
            ChosenAudio.Unreadable.class,
            unreadable ->
                assertThat(unreadable.failure()).hasCauseInstanceOf(WorkerJobException.class));
  }

  @Test
  @DisplayName("Should distinguish a missing named stream from a missing default audio stream")
  void shouldDistinguishAMissingNamedStreamFromAMissingDefaultAudioStream() throws Exception {
    Files.writeString(root.resolve("movie.mkv"), "{\"streams\":[]}");
    var reader = reader();
    var named = stereoJob();
    named.getDecisionBuilder().getAudioBuilder().setStreamIndex(2);

    assertThat(reader.readChosenAudio(named.build())).isEqualTo(new ChosenAudio.NotAnAudioStream());
    assertThat(reader.readChosenAudio(stereoJob().build()))
        .isInstanceOfSatisfying(
            ChosenAudio.Unreadable.class,
            unreadable ->
                assertThat(unreadable.failure())
                    .hasCauseInstanceOf(FfprobeExecutor.NotAnAudioStreamException.class));
  }

  @Test
  @DisplayName("Should leave the audio unread when the job names an invalid layout")
  void shouldLeaveTheAudioUnreadWhenTheJobNamesAnInvalidLayout() {
    var job = stereoJob();
    job.getDecisionBuilder().getAudioBuilder().setChannels(6);

    assertThat(reader().readChosenAudio(job.build())).isEqualTo(new ChosenAudio.NotRead());
  }

  @Test
  @DisplayName("Should report an unreadable source when the media file is missing")
  void shouldReportAnUnreadableSourceWhenTheMediaFileIsMissing() {
    assertThat(reader().readChosenAudio(stereoJob().build()))
        .isInstanceOfSatisfying(
            ChosenAudio.Unreadable.class,
            unreadable ->
                assertThat(unreadable.failure()).hasCauseInstanceOf(WorkerJobException.class));
  }

  @Test
  @DisplayName("Should cancel ffprobe and return a timeout when the read budget expires")
  void shouldCancelFfprobeAndReturnATimeoutWhenTheReadBudgetExpires() throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
    try (var blocked = new SilentFfprobe()) {
      var reader = new SourceAudioReader(sources(), blocked.executor(), Duration.ofSeconds(1));

      var audio = reader.readChosenAudio(stereoJob().build());

      assertThat(audio)
          .isInstanceOfSatisfying(
              ChosenAudio.Unreadable.class,
              unreadable -> assertThat(unreadable.failure()).isInstanceOf(TimeoutException.class));
      blocked.awaitKilled();
    }
  }

  @Test
  @DisplayName(
      "Should cancel ffprobe and restore the interrupt flag when the caller is interrupted")
  void shouldCancelFfprobeAndRestoreTheInterruptFlagWhenTheCallerIsInterrupted() throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
    try (var blocked = new SilentFfprobe()) {
      var reader = new SourceAudioReader(sources(), blocked.executor(), Duration.ofSeconds(30));
      var read =
          new FutureTask<>(
              () -> {
                var audio = reader.readChosenAudio(stereoJob().build());
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                return audio;
              });
      var caller = Thread.ofVirtual().start(read);
      blocked.awaitLaunched();

      caller.interrupt();

      assertThat(read.get(5, TimeUnit.SECONDS))
          .isInstanceOfSatisfying(
              ChosenAudio.Unreadable.class,
              unreadable ->
                  assertThat(unreadable.failure()).isInstanceOf(InterruptedException.class));
      blocked.awaitKilled();
    }
  }

  private SourceAudioReader reader() {
    return new SourceAudioReader(sources(), fileContentsProducer(), Duration.ofSeconds(5));
  }

  private WorkerMediaSourceResolver sources() {
    return new WorkerMediaSourceResolver(Map.of(SOURCE_NAMESPACE_ID, root));
  }

  private static VariantJob.Builder stereoJob() {
    var job = variantJobBuilder(TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE);
    job.getDecisionBuilder()
        .getAudioBuilder()
        .setMode(AudioMode.AUDIO_MODE_TRANSCODE)
        .setCodec("aac")
        .setChannels(2)
        .setBitrateBitsPerSecond(128_000)
        .setChannelLayout(AudioChannelLayout.AUDIO_CHANNEL_LAYOUT_STEREO);
    return job;
  }
}

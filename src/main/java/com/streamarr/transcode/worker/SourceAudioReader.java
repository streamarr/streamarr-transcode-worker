package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.fromProto;

import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.Speaker;
import com.streamarr.transcode.engine.SpeakerLayout;
import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.engine.TrackFrames;
import com.streamarr.transcode.probe.DownmixLevels;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.FirstAudioFrames;
import com.streamarr.transcode.probe.FirstSampleTime;
import com.streamarr.transcode.probe.SourceStarts;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
final class SourceAudioReader {

  @NonNull private final WorkerMediaSourceResolver sources;
  @NonNull private final FfprobeExecutor ffprobe;
  @NonNull private final Duration timeout;

  // ffprobe runs on a thread of its own, so the wait for it ends at the timeout even when the
  // process cannot exit, as one blocked on an unresponsive mount cannot; the interrupt then asks
  // the process to die.
  ChosenAudio readChosenAudio(VariantJob job) {
    var read = new FutureTask<ChosenAudio>(() -> readSourceAudio(job));
    Thread.ofVirtual().name("ffprobe-audio-" + fromProto(job.getJobAttemptId())).start(read);
    try {
      return read.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new ChosenAudio.Unreadable(e);
    } catch (ExecutionException e) {
      return chosenAudioAfter(e, job);
    } catch (TimeoutException e) {
      return new ChosenAudio.Unreadable(e);
    } finally {
      read.cancel(true);
    }
  }

  // The mapper refuses the job for the same reason. A source without the audio stream that the
  // job names, as each rendition does, makes the job invalid; a job that names none fails as it
  // did before names existed.
  private static ChosenAudio chosenAudioAfter(ExecutionException failure, VariantJob job) {
    return switch (failure.getCause()) {
      case InvalidJobSpecificationException _ -> new ChosenAudio.NotRead();
      case FfprobeExecutor.NotAnAudioStreamException _
          when WorkerVariantJobMapper.namesItsAudioStreams(job) ->
          new ChosenAudio.NotAnAudioStream();
      case null, default -> new ChosenAudio.Unreadable(failure);
    };
  }

  private ChosenAudio readSourceAudio(VariantJob job)
      throws ExecutionException, InterruptedException {
    if (job.getDecision().hasAudioRenditions()) {
      return readRenditionAudio(job);
    }

    var output = WorkerVariantJobMapper.audioLayoutOf(job).orElseThrow();
    var source = sources.resolve(job.getSource());
    var specifier = WorkerVariantJobMapper.audioStreamSpecifierOf(job);
    return new ChosenAudio.Read(readStream(source, specifier, output));
  }

  // Reads the first sample of each rendition's track, from which the renditions' grids count (ADR
  // 0043), and then, in ascending source stream index, the stream of each rendition that the job
  // encodes in a layout that it names or to FLAC. A FLAC frame holds its track's sample rate
  // divided by 20, so the read of a FLAC rendition's stream must name that rate. Every attempt
  // drops each copied packet that starts before zero, and the grids count from the copied default
  // track's first packet at or after zero. So when the copied default track starts before zero and
  // is neither Opus nor E-AC-3, the reads include that track's stream. The read of each of those
  // streams also decodes the stream's first packets. The engine counts a copied E-AC-3 track's
  // packets from the track's sample rate alone, so the worker reads such a default track's facts
  // and decodes none of the track's packets. A copied Opus track's PreSkip falls by the samples
  // of the packets before zero. The worker then reads each copied Opus track whose first packet
  // starts before zero, with the track's first packets, in ascending source stream index.
  //
  // An encode that holds its last frame filters each encoded rendition in a graph of its own, which
  // names the rendition's stream as its input. The engine keeps the one input for a stream that the
  // worker did not read as audio, and the held pictures of that input wait for all of the audio.
  // So the reads of such an encode include the stream of every rendition that it encodes, and take
  // only the facts of a stream that no rule above reads.
  private ChosenAudio readRenditionAudio(VariantJob job)
      throws ExecutionException, InterruptedException {
    var source = sources.resolve(job.getSource());
    var starts = ffprobe.readSourceStarts(source, WorkerVariantJobMapper.usedStreamsOf(job));
    var firstSamples = readFirstSamples(job, source, starts);
    var layouts = WorkerVariantJobMapper.renditionLayoutsOf(job);
    var flac = WorkerVariantJobMapper.flacRenditionsOf(job);
    var copiedDefault = copiedDefaultFromBeforeZero(job, firstSamples);
    var copiedEac3 = WorkerVariantJobMapper.copiedEac3RenditionStreamsOf(job);
    var decodedDefault = copiedDefault.filter(Predicate.not(copiedEac3::contains));
    var decoded =
        Stream.of(layouts.keySet().stream(), flac.stream(), decodedDefault.stream())
            .flatMap(Function.identity())
            .collect(Collectors.toSet());
    var held = WorkerVariantJobMapper.encodedRenditionStreamsOfAHold(job);
    var streams = Stream.concat(decoded.stream(), held.stream()).sorted().distinct().toList();
    var facts = new TreeMap<Integer, SourceAudio>();
    for (var streamIndex : streams) {
      var specifier = String.valueOf(streamIndex);
      if (!decoded.contains(streamIndex)) {
        var stream = ffprobe.readChosenAudio(source, specifier);
        facts.put(streamIndex, ChosenAudio.factsOf(stream, Optional.empty()));
        continue;
      }

      var read =
          flac.contains(streamIndex)
              ? ffprobe.readChosenAudioWithItsSampleRate(source, specifier, starts.inputStart())
              : ffprobe.readChosenAudioAndItsFirstFrames(source, specifier, starts.inputStart());
      var stream = read.facts();
      var mixes =
          Optional.ofNullable(layouts.get(streamIndex))
              .filter(layout -> mixesWithLoRoLevels(stream, layout))
              .isPresent();
      var levels = downmixLevelsWhen(mixes, source, specifier);
      var frames = read.firstFrames().map(SourceAudioReader::trackFramesOf);
      facts.put(streamIndex, ChosenAudio.factsOf(stream, levels, frames));
    }

    var eac3Default = copiedDefault.filter(copiedEac3::contains);
    if (eac3Default.isPresent()) {
      var streamIndex = eac3Default.orElseThrow();
      var stream = ffprobe.readChosenAudio(source, String.valueOf(streamIndex));
      facts.put(streamIndex, ChosenAudio.factsOf(stream, Optional.empty()));
    }

    for (var streamIndex : copiedOpusFromBeforeZero(job, firstSamples)) {
      var copied = ffprobe.readCopiedAudioAndItsFirstPackets(source, String.valueOf(streamIndex));
      facts.put(streamIndex, ChosenAudio.factsOf(copied));
    }

    return new ChosenAudio.RenditionsRead(facts, firstSamples);
  }

  // Returns the copied default track's stream when the job encodes a rendition, the track is not
  // Opus, and the track's first packet starts before zero. Only an encoded rendition counts a grid.
  // The worker reads a copied Opus track's first packets instead of its frames.
  private static Optional<Integer> copiedDefaultFromBeforeZero(
      VariantJob job, Map<Integer, StreamTime> firstSamples) {
    var copies = WorkerVariantJobMapper.copiedRenditionStreamsOf(job);
    if (copies.containsAll(WorkerVariantJobMapper.renditionStreamsOf(job))) {
      return Optional.empty();
    }

    var defaultTrack = job.getDecision().getAudioRenditions().getDefaultTrackStreamIndex();
    return Optional.ofNullable(firstSamples.get(defaultTrack))
        .filter(firstSample -> firstSample.ticks() < 0)
        .map(_ -> defaultTrack)
        .filter(copies::contains)
        .filter(
            streamIndex ->
                !WorkerVariantJobMapper.copiedOpusRenditionStreamsOf(job).contains(streamIndex));
  }

  private static List<Integer> copiedOpusFromBeforeZero(
      VariantJob job, Map<Integer, StreamTime> firstSamples) {
    return WorkerVariantJobMapper.copiedOpusRenditionStreamsOf(job).stream()
        .filter(
            streamIndex ->
                Optional.ofNullable(firstSamples.get(streamIndex))
                    .filter(firstSample -> firstSample.ticks() < 0)
                    .isPresent())
        .toList();
  }

  // A copied track's first sample is its first packet, which one more ffprobe run reads, in
  // ascending source stream index. An encoded track's is its stream's probed start, which the read
  // of the source's start times already holds.
  private Map<Integer, StreamTime> readFirstSamples(
      VariantJob job, Path source, SourceStarts starts)
      throws ExecutionException, InterruptedException {
    var firstSamples = new TreeMap<Integer, StreamTime>();
    var copies = WorkerVariantJobMapper.copiedRenditionStreamsOf(job);
    for (var streamIndex : WorkerVariantJobMapper.renditionStreamsOf(job)) {
      var first =
          copies.contains(streamIndex)
              ? ffprobe.readFirstSampleTime(
                  source, String.valueOf(streamIndex), starts.inputStart())
              : starts.probedStartOf(streamIndex);
      first.ifPresent(time -> firstSamples.put(streamIndex, streamTimeOf(time)));
    }

    return firstSamples;
  }

  private static StreamTime streamTimeOf(FirstSampleTime first) {
    return new StreamTime(first.ticks(), first.timeBaseNumerator(), first.timeBaseDenominator());
  }

  private static TrackFrames trackFramesOf(FirstAudioFrames frames) {
    return new TrackFrames(
        streamTimeOf(frames.firstFrameStart()), frames.firstFrameSamples(), frames.frameSamples());
  }

  private SourceAudio readStream(Path source, String specifier, SpeakerLayout output)
      throws ExecutionException, InterruptedException {
    var stream = ffprobe.readChosenAudio(source, specifier);
    var levels = downmixLevelsWhen(mixesWithLoRoLevels(stream, output), source, specifier);
    return ChosenAudio.factsOf(stream, levels);
  }

  // The levels of the stream's downmix, which one more ffprobe run reads when the encode mixes with
  // them.
  private Optional<DownmixLevels> downmixLevelsWhen(boolean mixes, Path source, String specifier)
      throws ExecutionException, InterruptedException {
    if (!mixes) {
      return Optional.empty();
    }

    return Optional.of(ffprobe.readDownmixLevels(source, specifier));
  }

  // ADR 0050: a stereo or mono downmix of AC-3 or E-AC-3 mixes its centre and surrounds at the
  // levels that the track signals. FFmpeg's decoder exports them only for a track with more than
  // two channels besides the low-frequency channel, which is the only kind that has either.
  private static boolean mixesWithLoRoLevels(ProbeStreamInfo stream, SpeakerLayout output) {
    var codec = stream.getCodec();
    if (!"ac3".equals(codec) && !"eac3".equals(codec) || output.channelCount() > 2) {
      return false;
    }

    var mainChannels =
        ChosenAudio.factsOf(stream, Optional.empty())
            .speakerLayout()
            .map(
                layout ->
                    layout.speakers().stream()
                        .filter(speaker -> speaker != Speaker.LFE && speaker != Speaker.LFE2)
                        .count())
            .orElse((long) stream.getChannels());
    return mainChannels > 2;
  }
}

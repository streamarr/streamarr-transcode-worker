package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import com.streamarr.transcode.engine.SourceAudio;
import com.streamarr.transcode.engine.StreamTime;
import com.streamarr.transcode.engine.TrackFrames;
import com.streamarr.transcode.probe.CopiedAudioStream;
import com.streamarr.transcode.probe.DownmixLevels;
import com.streamarr.transcode.probe.FirstAudioFrames;
import com.streamarr.transcode.probe.FirstSampleTime;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;

/** What the worker read of the audio that a job attempt encodes, before the attempt. */
sealed interface ChosenAudio {

  /** The job copies its audio, carries none, or encodes it without naming a layout. */
  record NotRead() implements ChosenAudio {}

  record Read(SourceAudio facts) implements ChosenAudio {}

  /**
   * The facts of each audio rendition that the job encodes in a layout that it names, and the time
   * of the first sample of each rendition's track, by the rendition's source stream index.
   */
  record RenditionsRead(
      Map<Integer, SourceAudio> factsByStreamIndex,
      Map<Integer, StreamTime> firstSamplesByStreamIndex)
      implements ChosenAudio {

    public RenditionsRead {
      factsByStreamIndex = Map.copyOf(factsByStreamIndex);
      firstSamplesByStreamIndex = Map.copyOf(firstSamplesByStreamIndex);
    }
  }

  /** The stream that the job names as its audio is not an audio stream of the source. */
  record NotAnAudioStream() implements ChosenAudio {}

  /** The read failed, so the attempt cannot choose how to encode the audio. */
  record Unreadable(Exception failure) implements ChosenAudio {}

  /** The facts of the stream that the variant's own segments carry, when the worker read it. */
  default Optional<SourceAudio> variantAudio() {
    return this instanceof Read(var facts) ? Optional.of(facts) : Optional.empty();
  }

  /** The facts of the rendition's stream, when the worker read that stream. */
  default Optional<SourceAudio> renditionAudio(int streamIndex) {
    return this instanceof RenditionsRead(var facts, _)
        ? Optional.ofNullable(facts.get(streamIndex))
        : Optional.empty();
  }

  /** The time of the first sample of the rendition's stream, when the worker read it. */
  default Optional<StreamTime> renditionFirstSample(int streamIndex) {
    return this instanceof RenditionsRead(_, var firstSamples)
        ? Optional.ofNullable(firstSamples.get(streamIndex))
        : Optional.empty();
  }

  static StreamTime streamTimeOf(FirstSampleTime first) {
    return new StreamTime(first.ticks(), first.timeBaseNumerator(), first.timeBaseDenominator());
  }

  static TrackFrames trackFramesOf(FirstAudioFrames frames) {
    return new TrackFrames(
        streamTimeOf(frames.firstFrameStart()), frames.firstFrameSamples(), frames.frameSamples());
  }

  static SourceAudio factsOf(ProbeStreamInfo stream, Optional<DownmixLevels> levels) {
    return factsOf(stream, levels, Optional.empty());
  }

  static SourceAudio factsOf(CopiedAudioStream stream) {
    return factsOf(stream.facts(), Optional.empty()).toBuilder()
        .firstPackets(stream.firstPackets())
        .build();
  }

  static SourceAudio factsOf(
      ProbeStreamInfo stream, Optional<DownmixLevels> levels, Optional<TrackFrames> frames) {
    return SourceAudio.builder()
        .frames(frames)
        .loRoLevels(levels.map(read -> new SourceAudio.LoRoLevels(read.center(), read.surround())))
        .codec(stream.getCodec())
        .profile(
            stream.hasAudioProfile() ? Optional.of(stream.getAudioProfile()) : Optional.empty())
        .channels(stream.getChannels())
        .channelLayout(
            stream.hasChannelLayout() ? Optional.of(stream.getChannelLayout()) : Optional.empty())
        .sampleFormat(
            stream.hasSampleFormat() ? Optional.of(stream.getSampleFormat()) : Optional.empty())
        .bitDepth(stream.hasBitDepth() ? OptionalInt.of(stream.getBitDepth()) : OptionalInt.empty())
        .sampleRate(
            stream.hasSampleRateHz()
                ? OptionalInt.of(stream.getSampleRateHz())
                : OptionalInt.empty())
        .build();
  }
}

package com.streamarr.transcode.probe;

import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import java.util.Optional;
import lombok.NonNull;

/**
 * What one ffprobe run read of the audio stream that a job attempt encodes: the stream's facts, and
 * the stream's first decoded frames when the run read frames of one length after the first.
 */
public record ChosenAudioStream(
    @NonNull ProbeStreamInfo facts, @NonNull Optional<FirstAudioFrames> firstFrames) {}

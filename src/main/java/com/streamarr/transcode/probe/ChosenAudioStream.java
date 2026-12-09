package com.streamarr.transcode.probe;

import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import java.util.Optional;
import lombok.NonNull;

/**
 * One ffprobe run reads the facts of the audio stream that a job attempt encodes. The same run
 * decodes the stream's first packets. {@code firstFrames} holds the frames that those packets give
 * when every frame after the first holds one length.
 */
public record ChosenAudioStream(
    @NonNull ProbeStreamInfo facts, @NonNull Optional<FirstAudioFrames> firstFrames) {}

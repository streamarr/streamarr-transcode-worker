package com.streamarr.transcode.engine;

import java.util.List;
import java.util.Optional;
import lombok.Builder;
import lombok.NonNull;

/**
 * What a job does with the source's streams. Its audio travels either in the variant's own
 * segments, as {@code audioDecision} says, or as {@code audioRenditions}, beside a variant whose
 * segments then carry video alone and whose {@code audioDecision} carries no audio.
 */
@Builder
public record TranscodeDecision(
    TranscodeMode transcodeMode,
    String videoCodecFamily,
    @NonNull VideoDecision videoDecision,
    AudioDecision audioDecision,
    @NonNull Optional<AudioRenditions> audioRenditions,
    SubtitleDecision subtitleDecision) {

  public TranscodeDecision {
    if (audioRenditions.isPresent() && carriesAudio(audioDecision)) {
      throw new IllegalArgumentException(
          "A job delivers its audio in the variant's segments or as renditions, not both");
    }

    if (audioRenditions.isPresent()) {
      audioDecision = AudioDecision.builder().mode(AudioMode.NONE).build();
    }
  }

  private static boolean carriesAudio(AudioDecision audio) {
    return audio != null && audio.mode() != AudioMode.NONE;
  }

  public static TranscodeDecisionBuilder builder() {
    return new TranscodeDecisionBuilder().audioRenditions(Optional.empty());
  }

  /**
   * The job's audio renditions in ascending source stream index, the order of the output's sound
   * tracks; empty when the variant's segments carry the audio.
   */
  public List<AudioRendition> renditions() {
    return audioRenditions.map(AudioRenditions::renditions).orElse(List.of());
  }
}

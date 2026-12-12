package com.streamarr.transcode.probe.container.matroska;

import com.streamarr.transcode.probe.container.ContainerIndexException;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/** Facts read directly from a Matroska segment's Info and Tracks. */
@Slf4j
public final class MatroskaSourceFacts {

  private static final long WRITING_APP = 0x5741L;
  private static final long VIDEO = 0xE0L;
  private static final long COLOUR = 0x55B0L;
  private static final long MAX_CLL = 0x55BCL;
  private static final long MAX_FALL = 0x55BDL;
  private static final long MASTERING_METADATA = 0x55D0L;

  private MatroskaSourceFacts() {}

  public static Optional<String> writingApp(Path source) {
    try (var channel = FileChannel.open(source, StandardOpenOption.READ)) {
      return MatroskaFile.TopLevel.info(channel)
          .flatMap(info -> MatroskaFile.string(info, WRITING_APP));
    } catch (IOException
        | ContainerIndexException
        | BufferUnderflowException
        | IllegalArgumentException failure) {
      log.warn("The probe could not read the Matroska WritingApp of {}", source, failure);
      return Optional.empty();
    }
  }

  /**
   * The track's Colour, the first that any of its Video elements holds, as FFmpeg takes it; none
   * when the track holds none, and empty when the probe cannot read it.
   */
  public static Optional<Colour> colour(Path source, int videoTrackOrdinal) {
    try (var channel = FileChannel.open(source, StandardOpenOption.READ)) {
      return MatroskaFile.TopLevel.tracks(channel)
          .map(tracks -> MatroskaFile.videoTrack(tracks, videoTrackOrdinal))
          .map(
              track ->
                  MatroskaFile.firstChildOfAny(track, VIDEO, COLOUR)
                      .map(
                          colour ->
                              new Colour(
                                  lightLevel(colour),
                                  MatroskaFile.child(colour, MASTERING_METADATA).isPresent()))
                      .orElse(Colour.NONE));
    } catch (IOException
        | ContainerIndexException
        | BufferUnderflowException
        | IllegalArgumentException failure) {
      log.warn("The probe could not read the Matroska Colour element of {}", source, failure);
      return Optional.empty();
    }
  }

  private static Optional<LightLevel> lightLevel(ByteBuffer colour) {
    var maxContent = MatroskaFile.unsigned(colour, MAX_CLL);
    var maxAverage = MatroskaFile.unsigned(colour, MAX_FALL);
    if (maxContent.isEmpty() && maxAverage.isEmpty()) {
      return Optional.empty();
    }

    return Optional.of(new LightLevel(maxContent.orElse(0L), maxAverage.orElse(0L)));
  }

  public record LightLevel(long maxContent, long maxAverage) {}

  public record Colour(Optional<LightLevel> lightLevel, boolean hasMasteringMetadata) {

    static final Colour NONE = new Colour(Optional.empty(), false);
  }
}

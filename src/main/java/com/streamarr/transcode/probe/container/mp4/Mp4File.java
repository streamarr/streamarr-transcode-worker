package com.streamarr.transcode.probe.container.mp4;

import static com.streamarr.transcode.probe.container.mp4.Mp4MovieBox.child;
import static com.streamarr.transcode.probe.container.mp4.Mp4MovieBox.children;
import static com.streamarr.transcode.probe.container.mp4.Mp4MovieBox.skip;

import com.streamarr.transcode.probe.container.ContainerIndexException;
import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;

/** Source facts read from MP4 or MOV boxes that ffprobe's stream descriptions cannot establish. */
@Slf4j
public final class Mp4File {

  private Mp4File() {}

  public static Optional<String> majorBrand(Path source) throws IOException {
    try (var channel = FileChannel.open(source, StandardOpenOption.READ)) {
      return Mp4MovieBox.majorBrand(channel);
    } catch (ContainerIndexException | BufferUnderflowException failure) {
      log.warn("The probe found no usable MP4 major brand in {}", source, failure);
      return Optional.empty();
    }
  }

  /**
   * The number of sample entries of each track, by track ID. FFmpeg reads every trak, so an ID that
   * several traks carry names no single track and gets no count.
   */
  public static Optional<Map<Long, Long>> sampleEntryCounts(Path source) throws IOException {
    try (var channel = FileChannel.open(source, StandardOpenOption.READ)) {
      var tracks = children(Mp4MovieBox.read(channel), "trak");
      var trackIds = tracks.stream().map(Mp4MovieBox::trackId).toList();
      var counts = new HashMap<Long, Long>();
      for (var index = 0; index < tracks.size(); index++) {
        var trackId = trackIds.get(index);
        if (Collections.frequency(trackIds, trackId) == 1) {
          sampleDescription(tracks.get(index))
              .ifPresent(box -> counts.put(trackId, entryCount(box)));
        }
      }

      return Optional.of(Map.copyOf(counts));
    } catch (ContainerIndexException | BufferUnderflowException failure) {
      log.warn("The probe could not read the MP4 sample entries of {}", source, failure);
      return Optional.empty();
    }
  }

  private static Optional<ByteBuffer> sampleDescription(ByteBuffer track) {
    return child(track, "mdia")
        .flatMap(media -> child(media, "minf"))
        .flatMap(info -> child(info, "stbl"))
        .flatMap(table -> child(table, "stsd"));
  }

  // The entry_count follows the box's version and flags.
  private static long entryCount(ByteBuffer sampleDescription) {
    skip(sampleDescription, 4);
    return Integer.toUnsignedLong(sampleDescription.getInt());
  }
}

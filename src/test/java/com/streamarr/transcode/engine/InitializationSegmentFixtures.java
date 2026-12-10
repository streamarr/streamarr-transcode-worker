package com.streamarr.transcode.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.util.List;

/**
 * Reads the initialization segments that the pinned worker image wrote;
 * src/test/resources/initialization-segments/README.md describes each one and how to record them
 * again.
 */
final class InitializationSegmentFixtures {

  // An stsd holds its version, flags and entry_count before its sample entries.
  private static final int SAMPLE_DESCRIPTION_FIELDS = 8;
  // A dOps box holds its Version and OutputChannelCount before its PreSkip (Encapsulation of
  // Opus in ISO Base Media File Format, 4.3.2).
  private static final int DOPS_FIELDS_BEFORE_PRE_SKIP = 2;

  private InitializationSegmentFixtures() {}

  static byte[] bytesOfInitializationSegment(String file) {
    try (var stream =
        InitializationSegmentFixtures.class.getResourceAsStream(
            "/initialization-segments/" + file)) {
      assertThat(stream).as("initialization segment %s", file).isNotNull();
      return stream.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static InitializationSegment initializationSegment(String file) {
    return new InitializationSegment(bytesOfInitializationSegment(file));
  }

  static List<Integer> opusPreSkipsOf(InitializationSegment segment) {
    return sampleEntriesOf(segment).stream()
        .map(
            entry ->
                CodecConfigurationReader.audioChildrenOf(entry)
                    .requiredChild("dOps")
                    .fields()
                    .skip(DOPS_FIELDS_BEFORE_PRE_SKIP)
                    .u16())
        .toList();
  }

  static List<BoxView> sampleEntriesOf(InitializationSegment segment) {
    return new BoxView("initialization segment", ByteBuffer.wrap(segment.bytes()))
        .requiredChild("moov")
        .requiredChild("trak")
        .requiredChild("mdia")
        .requiredChild("minf")
        .requiredChild("stbl")
        .requiredChild("stsd")
        .after(SAMPLE_DESCRIPTION_FIELDS)
        .children();
  }
}

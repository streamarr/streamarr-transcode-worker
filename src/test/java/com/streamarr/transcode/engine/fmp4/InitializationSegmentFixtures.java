package com.streamarr.transcode.engine.fmp4;

import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.VideoDecision;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * Reads the initialization segments that the pinned worker image wrote;
 * src/test/resources/initialization-segments/README.md describes each one and how to record them
 * again.
 */
public final class InitializationSegmentFixtures {

  // An stsd holds its version, flags and entry_count before its sample entries.
  private static final int SAMPLE_DESCRIPTION_FIELDS = 8;
  // A dOps box holds its Version and OutputChannelCount before its PreSkip (Encapsulation of
  // Opus in ISO Base Media File Format, 4.3.2).
  private static final int DOPS_FIELDS_BEFORE_PRE_SKIP = 2;
  private static final byte[] DOPS_TYPE = "dOps".getBytes(StandardCharsets.US_ASCII);
  private static final int PRE_SKIP_AFTER_DOPS_TYPE =
      DOPS_TYPE.length + DOPS_FIELDS_BEFORE_PRE_SKIP;

  private InitializationSegmentFixtures() {}

  public static byte[] bytesOfInitializationSegment(String file) {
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

  /**
   * Returns the segment's bytes with the given PreSkip, big-endian, in the two PreSkip bytes after
   * each dOps type that a byte search finds. The search reads no box, so an expectation built with
   * it does not depend on the box reader that the worker uses.
   */
  static byte[] withEveryPreSkipOf(byte[] segment, int preSkip) {
    var bytes = segment.clone();
    IntStream.rangeClosed(0, segment.length - DOPS_TYPE.length)
        .filter(
            at -> Arrays.equals(segment, at, at + DOPS_TYPE.length, DOPS_TYPE, 0, DOPS_TYPE.length))
        .forEach(
            at -> {
              bytes[at + PRE_SKIP_AFTER_DOPS_TYPE] = (byte) (preSkip >>> Byte.SIZE);
              bytes[at + PRE_SKIP_AFTER_DOPS_TYPE + 1] = (byte) preSkip;
            });
    return bytes;
  }

  public static List<Integer> opusPreSkipsOf(byte[] bytes) {
    return opusPreSkipsOf(new InitializationSegment(bytes));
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

  public static boolean passesAfterRewrite(byte[] bytes, VideoDecision.Encode decision) {
    try {
      // The producer checks the initialization segment that it delivers, after its rewrite.
      VideoOutputCheck.requireMatch(
          decision,
          InitializationSegmentRewrite.rewrite(decision, new InitializationSegment(bytes)));
      return true;
    } catch (FragmentedMp4Exception _) {
      return false;
    }
  }

  // The NAL unit types of the hvcC arrays whose array_completeness bit is set.
  public static Set<Integer> completeArrayTypes(byte[] initializationSegment) {
    var sampleEntry =
        CodecConfigurationReader.firstVideoSampleEntryOf(
                new InitializationSegment(initializationSegment))
            .orElseThrow();
    var hvcC =
        sampleEntry
            .after(CodecConfigurationReader.VISUAL_SAMPLE_ENTRY_BYTES)
            .requiredChild("hvcC")
            .fields();
    hvcC.skip(CodecConfigurationReader.HVCC_FIELDS_BEFORE_ARRAYS);
    var arrays = hvcC.u8();
    var complete = new HashSet<Integer>();
    for (var array = 0; array < arrays; array++) {
      var completenessAndType = hvcC.u8();
      var nalUnits = hvcC.u16();
      for (var nalUnit = 0; nalUnit < nalUnits; nalUnit++) {
        hvcC.skip(hvcC.u16());
      }

      if ((completenessAndType & 0x80) != 0) {
        complete.add(completenessAndType & 0x3F);
      }
    }

    return complete;
  }
}

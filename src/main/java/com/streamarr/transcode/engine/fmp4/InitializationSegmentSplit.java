package com.streamarr.transcode.engine.fmp4;

import static com.streamarr.transcode.engine.fmp4.BoxBytes.box;
import static com.streamarr.transcode.engine.fmp4.BoxBytes.bytesOf;
import static com.streamarr.transcode.engine.fmp4.BoxBytes.concat;

import com.streamarr.transcode.engine.BitstreamRewrite;
import com.streamarr.transcode.engine.VideoDecision;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.SequencedMap;
import java.util.Set;
import lombok.Builder;
import lombok.NonNull;

/**
 * Splits the initialization segment of an output that holds several tracks, such as a rendition
 * job's video and its renditions' audio, into the initialization segment that FFmpeg writes for
 * each track alone (ADR 0043). Each keeps the output's {@code ftyp} without the brands that only
 * another track earns, and the output's {@code moov} with that track's {@code trak} and {@code
 * trex} alone, where the track is track 1, enabled, in the alternate group that FFmpeg gives a lone
 * track of its type. Every box it writes has a compact header, as FFmpeg writes them.
 *
 * <p>A rendition that drops priming samples from the start of its track lowers the PreSkip of its
 * Opus track's {@code dOps} box by those samples, so that a decoder discards only the priming
 * samples that the rendition keeps.
 */
final class InitializationSegmentSplit {

  private static final String VIDEO_HANDLER = "vide";
  private static final String SOUND_HANDLER = "soun";
  // FFmpeg's mp4 muxer lists av01 when any track is AV1, and dby1 when any track is AC-3, E-AC-3
  // or TrueHD or carries a Dolby Vision configuration (libavformat/movenc.c, mov_write_ftyp_tag).
  private static final String AV1_BRAND = "av01";
  private static final String DOLBY_BRAND = "dby1";
  private static final Set<String> DOLBY_AUDIO_SAMPLE_ENTRIES = Set.of("ac-3", "ec-3", "mlpa");
  // The ftyp's major brand and minor version, before its compatible brands.
  private static final int FTYP_FIELDS = 8;
  private static final int BRAND_BYTES = 4;
  // The last byte of a full box's flags, whose lowest bit is tkhd's track_enabled.
  private static final int LAST_FLAGS_BYTE = 3;
  private static final int TRACK_ENABLED = 0x01;
  // A trex's track_ID, after its version and flags (ISO/IEC 14496-12 8.8.3).
  private static final int TREX_TRACK_ID = 4;
  // A full box's version and flags, such as an esds's before its ES_Descriptor.
  private static final int FULL_BOX_FIELDS = 4;
  // An stsd's version, flags and entry_count, before its sample entries.
  private static final int SAMPLE_DESCRIPTION_FIELDS = 8;
  // A dOps box holds its PreSkip after its Version and OutputChannelCount (Encapsulation of Opus in
  // ISO Base Media File Format, 4.3.2).
  private static final int OPUS_PRE_SKIP = 2;
  private static final int LONE_TRACK_ID = 1;

  private InitializationSegmentSplit() {}

  /**
   * The initialization segment of each track that the output's {@code moov} declares, keyed by the
   * track's ID in the output, in the order of its {@code trak} boxes.
   *
   * @param video the job's video decision, whose copy that strips Dolby Vision leaves out of the
   *     video's sample entry the Dolby Vision configuration for which FFmpeg lists {@code dby1}
   * @throws FragmentedMp4Exception with {@link FragmentedMp4Exception.Reason#MALFORMED_BOX} when a
   *     box on the way to a track's fields is missing or too short, a track's {@code stsd} counts
   *     other sample entries than it holds, or the {@code mvex} holds no {@code trex} of a track;
   *     with {@link FragmentedMp4Exception.Reason#OUTPUT_MISMATCH} when a track is neither video
   *     nor sound
   */
  static SequencedMap<Long, InitializationSegment> byTrack(
      @NonNull VideoDecision video, @NonNull InitializationSegment output) {
    var segment = new BoxView("initialization segment", ByteBuffer.wrap(output.bytes()));
    var ftyp = segment.requiredChild("ftyp");
    var moov = segment.requiredChild("moov");
    var mvex = moov.requiredChild("mvex");
    var split = new LinkedHashMap<Long, InitializationSegment>();
    for (var trak : moov.children("trak")) {
      var lone = LoneTrak.of(trak);
      requireTrex(mvex, lone.trackId());
      split.put(
          lone.trackId(),
          new InitializationSegment(concat(ftypOf(ftyp, lone, video), moovOf(moov, lone))));
    }

    return Collections.unmodifiableSequencedMap(split);
  }

  /**
   * Returns the lone track's initialization segment with the PreSkip of the {@code dOps} box of
   * each of its sample entries lowered by the priming samples that a rendition drops, and never
   * below 0.
   *
   * @throws FragmentedMp4Exception with {@link FragmentedMp4Exception.Reason#MALFORMED_BOX} when a
   *     box on the way to the track's sample entries is missing, its {@code stsd} counts other
   *     sample entries than it holds, or a {@code dOps} box ends before its PreSkip
   */
  static InitializationSegment withOpusPreSkipLoweredBy(
      @NonNull InitializationSegment lone, int droppedPrimingSamples) {
    var bytes = lone.bytes().clone();
    var trak =
        new BoxView("initialization segment", ByteBuffer.wrap(bytes))
            .requiredChild("moov")
            .requiredChild("trak");
    LoneTrak.sampleEntriesOf(trak).stream()
        .flatMap(entry -> CodecConfigurationReader.audioChildrenOf(entry).children("dOps").stream())
        .forEach(dOps -> lowerPreSkip(dOps, droppedPrimingSamples));
    return new InitializationSegment(bytes);
  }

  private static void lowerPreSkip(BoxView dOps, int droppedPrimingSamples) {
    var fields = dOps.body();
    if (fields.remaining() < OPUS_PRE_SKIP + Short.BYTES) {
      throw FragmentedMp4Exception.malformed("dOps ends before its PreSkip");
    }

    var preSkip = Short.toUnsignedInt(fields.getShort(OPUS_PRE_SKIP));
    fields.putShort(OPUS_PRE_SKIP, (short) Math.max(0, preSkip - droppedPrimingSamples));
  }

  private static void requireTrex(BoxView mvex, long trackId) {
    if (mvex.children("trex").stream().noneMatch(trex -> trackIdOfTrex(trex) == trackId)) {
      throw FragmentedMp4Exception.malformed("mvex holds no trex of track " + trackId);
    }
  }

  private static byte[] ftypOf(BoxView ftyp, LoneTrak trak, VideoDecision video) {
    var brands = ftyp.after(FTYP_FIELDS).fields();
    var kept = new ByteArrayOutputStream();
    kept.writeBytes(bytesOf(ftyp.body().slice(0, FTYP_FIELDS)));
    while (brands.remaining() > 0) {
      var brand = brands.bytes(BRAND_BYTES);
      if (earns(trak, new String(brand, StandardCharsets.US_ASCII), video)) {
        kept.writeBytes(brand);
      }
    }

    return box("ftyp", kept.toByteArray());
  }

  // FFmpeg decides both brands from the track's stream. Its sample entries show its codec, and its
  // Dolby Vision configuration only where the muxer writes the record.
  private static boolean earns(LoneTrak trak, String brand, VideoDecision video) {
    return switch (brand) {
      case AV1_BRAND ->
          trak.sampleEntries().stream().anyMatch(entry -> entry.type().equals(AV1_BRAND));
      case DOLBY_BRAND -> earnsDolbyBrand(trak, video);
      default -> true;
    };
  }

  // The muxer writes a Dolby Vision record only at unofficial compliance or laxer, which a copy
  // that strips Dolby Vision runs at only beside a TrueHD rendition, but lists dby1 for the
  // configuration at any compliance.
  private static boolean earnsDolbyBrand(LoneTrak trak, VideoDecision video) {
    if (trak.handler().equals(SOUND_HANDLER)) {
      return trak.sampleEntries().stream()
          .anyMatch(entry -> DOLBY_AUDIO_SAMPLE_ENTRIES.contains(entry.type()));
    }

    return video.lists(BitstreamRewrite.STRIP_DOLBY_VISION)
        || trak.sampleEntries().stream()
            .anyMatch(InitializationSegmentSplit::holdsDolbyVisionRecord);
  }

  private static boolean holdsDolbyVisionRecord(BoxView videoSampleEntry) {
    return videoSampleEntry
        .after(CodecConfigurationReader.VISUAL_SAMPLE_ENTRY_BYTES)
        .children()
        .stream()
        .anyMatch(child -> DolbyVisionRecord.BOX_TYPES.contains(child.type()));
  }

  private static byte[] moovOf(BoxView moov, LoneTrak lone) {
    var children =
        moov.children().stream().map(child -> moovChildOf(child, lone)).toArray(byte[][]::new);
    return box("moov", concat(children));
  }

  private static byte[] moovChildOf(BoxView child, LoneTrak lone) {
    return switch (child.type()) {
      case "trak" -> trakOf(child, lone);
      case "mvex" -> mvexOf(child, lone.trackId());
      default -> box(child.type(), bytesOf(child.body()));
    };
  }

  private static byte[] trakOf(BoxView trak, LoneTrak lone) {
    if (new TrackBox(trak).trackId() != lone.trackId()) {
      return new byte[0];
    }

    return box("trak", bytesOf(lone.trak().body()));
  }

  private static byte[] mvexOf(BoxView mvex, long trackId) {
    var children =
        mvex.children().stream().map(child -> mvexChildOf(child, trackId)).toArray(byte[][]::new);
    return box("mvex", concat(children));
  }

  private static byte[] mvexChildOf(BoxView child, long trackId) {
    if (!child.type().equals("trex")) {
      return box(child.type(), bytesOf(child.body()));
    }

    if (trackIdOfTrex(child) != trackId) {
      return new byte[0];
    }

    var body = bytesOf(child.body());
    ByteBuffer.wrap(body).putInt(TREX_TRACK_ID, LONE_TRACK_ID);
    return box("trex", body);
  }

  private static long trackIdOfTrex(BoxView trex) {
    return trex.fields().skip(TREX_TRACK_ID).u32();
  }

  // One track of the output made lone: its ID in the output, its handler, and a rewritten copy of
  // its trak, which its sample entries view.
  @Builder
  private record LoneTrak(long trackId, String handler, List<BoxView> sampleEntries, BoxView trak) {

    // Each change writes a field of the copy through BoxView slices, which share its bytes; no
    // field changes its size.
    static LoneTrak of(BoxView trak) {
      var copy = new BoxView("trak", ByteBuffer.wrap(bytesOf(trak.body())));
      var trackId = new TrackBox(copy).trackId();
      var handler = new TrackBox(copy).handler();
      makeLone(copy.requiredChild("tkhd"), alternateGroupOf(handler));
      var sampleEntries = sampleEntriesOf(copy);
      if (handler.equals(SOUND_HANDLER)) {
        sampleEntries.stream()
            .flatMap(
                entry -> CodecConfigurationReader.audioChildrenOf(entry).children("esds").stream())
            .forEach(LoneTrak::renumberElementaryStream);
      }

      return LoneTrak.builder()
          .trackId(trackId)
          .handler(handler)
          .sampleEntries(sampleEntries)
          .trak(copy)
          .build();
    }

    private static void makeLone(BoxView tkhd, int alternateGroup) {
      var offsets = TrackHeaderOffsets.of(tkhd.fields().u8());
      var fields = tkhd.body();
      if (fields.remaining() < offsets.alternateGroup() + Short.BYTES) {
        throw FragmentedMp4Exception.malformed("tkhd ends before its alternate_group");
      }

      fields.put(LAST_FLAGS_BYTE, (byte) (fields.get(LAST_FLAGS_BYTE) | TRACK_ENABLED));
      fields.putInt(offsets.trackId(), LONE_TRACK_ID);
      fields.putShort(offsets.alternateGroup(), (short) alternateGroup);
    }

    // The alternate group that FFmpeg gives a track when no other track of its type is default:
    // its media type, 0 for video and 1 for audio (libavformat/movenc.c, mov_write_tkhd_tag).
    private static int alternateGroupOf(String handler) {
      return switch (handler) {
        case VIDEO_HANDLER -> 0;
        case SOUND_HANDLER -> 1;
        default ->
            throw new FragmentedMp4Exception(
                Reason.OUTPUT_MISMATCH, "the output holds a " + handler + " track");
      };
    }

    // Every sample entry of the track's stsd, which FFmpeg lists one more of when a copied packet
    // carries new codec configuration (libavformat/movenc.c, mov_write_stsd_tag).
    private static List<BoxView> sampleEntriesOf(BoxView trak) {
      var stsd =
          trak.requiredChild("mdia")
              .requiredChild("minf")
              .requiredChild("stbl")
              .requiredChild("stsd");
      var entryCount = stsd.fields().skip(FULL_BOX_FIELDS).u32();
      var entries = stsd.after(SAMPLE_DESCRIPTION_FIELDS).children();
      if (entries.isEmpty() || entries.size() != entryCount) {
        throw FragmentedMp4Exception.malformed(
            "stsd counts " + entryCount + " sample entries and holds " + entries.size());
      }

      return entries;
    }

    // The ES_Descriptor's ES_ID, which FFmpeg sets to the track's ID (ISO/IEC 14496-1 7.2.6.5).
    private static void renumberElementaryStream(BoxView esds) {
      var fields = esds.fields().skip(FULL_BOX_FIELDS);
      CodecConfigurationReader.requireDescriptor(fields, CodecConfigurationReader.ES_DESCRIPTOR);
      if (fields.remaining() < Short.BYTES) {
        throw FragmentedMp4Exception.malformed("esds ends before its ES_ID");
      }

      esds.body().putShort(esds.body().remaining() - fields.remaining(), (short) LONE_TRACK_ID);
    }
  }

  // The offsets of a tkhd body's track_ID and alternate_group. Version 0 has 32-bit times and
  // duration before them, and version 1 64-bit ones (ISO/IEC 14496-12 8.3.2).
  private record TrackHeaderOffsets(int trackId, int alternateGroup) {

    private static final TrackHeaderOffsets VERSION_0 = new TrackHeaderOffsets(12, 34);
    private static final TrackHeaderOffsets VERSION_1 = new TrackHeaderOffsets(20, 46);

    static TrackHeaderOffsets of(int version) {
      if (version == 1) {
        return VERSION_1;
      }

      return VERSION_0;
    }
  }
}

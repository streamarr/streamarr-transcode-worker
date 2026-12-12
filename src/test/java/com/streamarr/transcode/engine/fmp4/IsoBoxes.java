package com.streamarr.transcode.engine.fmp4;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.function.LongFunction;
import lombok.Builder;

/** Writes the ISOBMFF boxes of a fragmented MP4 stream for reader tests. */
public final class IsoBoxes {

  static final int VIDEO_TRACK_ID = 1;
  public static final int AUDIO_TRACK_ID = 2;
  public static final int SYNC_SAMPLE_FLAGS = 0x0200_0000;
  public static final int NON_SYNC_SAMPLE_FLAGS = 0x0101_0000;

  /** A full box's version 1, to combine with its flags. */
  static final int VERSION_1 = 1 << 24;

  static final int TFHD_BASE_DATA_OFFSET = 0x000001;
  static final int TFHD_SAMPLE_DESCRIPTION_INDEX = 0x000002;
  static final int TFHD_DEFAULT_SAMPLE_DURATION = 0x000008;
  static final int TFHD_DEFAULT_SAMPLE_SIZE = 0x000010;
  static final int TFHD_DEFAULT_SAMPLE_FLAGS = 0x000020;
  static final int TFHD_DEFAULT_BASE_IS_MOOF = 0x020000;

  static final int TRUN_DATA_OFFSET = 0x000001;
  static final int TRUN_FIRST_SAMPLE_FLAGS = 0x000004;
  static final int TRUN_SAMPLE_DURATION = 0x000100;
  static final int TRUN_SAMPLE_SIZE = 0x000200;
  static final int TRUN_SAMPLE_FLAGS = 0x000400;
  static final int TRUN_SAMPLE_COMPOSITION_TIME_OFFSET = 0x000800;

  private static final int TKHD_ENABLED_IN_MOVIE = 0x000003;
  private static final int SAMPLE_BYTES = 1;
  private static final int COMPACT_HEADER_BYTES = 8;

  private IsoBoxes() {}

  public static byte[] box(String type, byte[]... payloads) {
    var body = concat(payloads);
    return concat(u32(8L + body.length), fourcc(type), body);
  }

  public static byte[] fullBox(String type, int versionAndFlags, byte[]... payloads) {
    return box(type, u32(Integer.toUnsignedLong(versionAndFlags)), concat(payloads));
  }

  public static byte[] largeSizeBox(String type, byte[] body) {
    return concat(u32(1), fourcc(type), u64(16L + body.length), body);
  }

  public static byte[] header(long size, String type) {
    return concat(u32(size), fourcc(type));
  }

  static byte[] largeSizeHeader(long size, String type) {
    return concat(u32(1), fourcc(type), u64(size));
  }

  public static byte[] ftyp() {
    return box("ftyp", fourcc("iso6"), u32(512), fourcc("iso6"), fourcc("cmfc"), fourcc("mp41"));
  }

  public static byte[] moov(Track... tracks) {
    var traks = Arrays.stream(tracks).map(Track::trak).toArray(byte[][]::new);
    var trexes = Arrays.stream(tracks).map(Track::trex).toArray(byte[][]::new);
    return box("moov", fullBox("mvhd", 0, new byte[96]), concat(traks), box("mvex", trexes));
  }

  public static byte[] videoAndAudioMoov() {
    return moov(Track.video().build(), Track.audio().build());
  }

  /**
   * A moof whose runs point at their samples, one byte each and track by track, in an mdat that
   * starts right after it with a compact header.
   */
  public static byte[] moof(TrackFragment... trackFragments) {
    return moofFollowedBy(COMPACT_HEADER_BYTES, trackFragments);
  }

  /** A moof whose runs point at their samples in an mdat whose header has the given length. */
  static byte[] moofFollowedBy(int mdatHeaderBytes, TrackFragment... trackFragments) {
    return pointedAtMdatBody(
        0, mdatHeaderBytes, dataStart -> moofWithDataAt(dataStart, trackFragments));
  }

  /**
   * The moof a builder writes for the position where the body of the mdat after it starts, when
   * that mdat has a compact header: pass the moof's stream position for a tfhd base-data-offset, or
   * 0 for data offsets that count from the moof.
   */
  static byte[] moofPointingAtItsMdat(long moofPosition, LongFunction<byte[]> moofWithDataAt) {
    return pointedAtMdatBody(moofPosition, COMPACT_HEADER_BYTES, moofWithDataAt);
  }

  private static byte[] pointedAtMdatBody(
      long moofPosition, int mdatHeaderBytes, LongFunction<byte[]> moofWithDataAt) {
    var moofBytes = moofWithDataAt.apply(0).length;
    return moofWithDataAt.apply(moofPosition + moofBytes + mdatHeaderBytes);
  }

  private static byte[] moofWithDataAt(long dataStart, TrackFragment... trackFragments) {
    var trafs = new byte[trackFragments.length][];
    var dataOffset = Math.toIntExact(dataStart);
    for (var index = 0; index < trackFragments.length; index++) {
      trafs[index] = trackFragments[index].traf(dataOffset);
      dataOffset += trackFragments[index].sampleBytes();
    }

    return box("moof", fullBox("mfhd", 0, u32(1)), concat(trafs));
  }

  /**
   * An initialization segment and one keyframe fragment a frame past each second, at 24000/1001
   * frames per second in the 24 kHz video timescale, whose video samples last as given, so that
   * fragment {@code n} opens segment {@code n} of a 1 s period.
   */
  public static byte[] oneSecondKeyframeFragments(
      List<List<Integer>> sampleDurationsOfEachFragment) {
    var output = new ByteArrayOutputStream();
    output.writeBytes(ftyp());
    output.writeBytes(videoAndAudioMoov());
    for (var index = 0; index < sampleDurationsOfEachFragment.size(); index++) {
      var durations = sampleDurationsOfEachFragment.get(index);
      output.writeBytes(
          moof(
              videoTraf()
                  .baseMediaDecodeTime(index * 24_024L)
                  .firstSampleFlags(SYNC_SAMPLE_FLAGS)
                  .sampleDurations(durations)
                  .build()));
      output.writeBytes(mdat(durations.size() * SAMPLE_BYTES));
    }

    return output.toByteArray();
  }

  public static byte[] mdat(int payloadBytes) {
    var payload = new byte[payloadBytes];
    Arrays.fill(payload, (byte) 0x5A);
    return box("mdat", payload);
  }

  /** A {@code tfhd} whose data offsets are relative to the {@code moof}, with no default fields. */
  static byte[] tfhd(int trackId) {
    return fullBox("tfhd", TFHD_DEFAULT_BASE_IS_MOOF, u32(trackId));
  }

  /** A version 1 {@code tfdt}, whose decode time is a signed 64-bit value. */
  static byte[] tfdt(long baseMediaDecodeTime) {
    return fullBox("tfdt", VERSION_1, u64(baseMediaDecodeTime));
  }

  public static TrackFragment.TrackFragmentBuilder videoTraf() {
    return TrackFragment.builder().trackId(VIDEO_TRACK_ID);
  }

  public static TrackFragment.TrackFragmentBuilder audioTraf() {
    return TrackFragment.builder().trackId(AUDIO_TRACK_ID).defaultSampleFlags(SYNC_SAMPLE_FLAGS);
  }

  public static byte[] u16(int value) {
    return ByteBuffer.allocate(2).putShort((short) value).array();
  }

  public static byte[] u32(long value) {
    return ByteBuffer.allocate(4).putInt((int) value).array();
  }

  static byte[] u64(long value) {
    return ByteBuffer.allocate(8).putLong(value).array();
  }

  public static byte[] fourcc(String type) {
    return type.getBytes(StandardCharsets.ISO_8859_1);
  }

  public static byte[] concat(byte[]... parts) {
    var out = new ByteArrayOutputStream();
    for (var part : parts) {
      out.writeBytes(part);
    }

    return out.toByteArray();
  }

  /**
   * One {@code trak} of the {@code moov} and its {@code trex} defaults.
   *
   * @param sampleEntry the one sample entry of the track's {@code stsd}
   */
  @Builder
  public record Track(
      int trackId,
      String handler,
      long timescale,
      int defaultSampleDuration,
      int defaultSampleFlags,
      int headerVersion,
      int alternateGroup,
      byte[] sampleEntry) {

    // H.264 High at level 1.0, 8-bit 4:2:0, as the libx264 recordings declare it: avc1.64000A.
    private static final byte[] HIGH_LEVEL_ONE_AVC_ENTRY =
        box(
            "avc1",
            new byte[78],
            box("avcC", HexFormat.of().parseHex("0164000AFFE10002676401000268EBFDF8F800")));
    // AAC LC: mp4a.40.2.
    private static final byte[] AAC_LC_ENTRY =
        box(
            "mp4a",
            new byte[28],
            fullBox(
                "esds",
                0,
                HexFormat.of()
                    .parseHex(
                        "038080800000010004808080004015"
                            + "0000000000000000000000"
                            + "05808080021190")));

    public static TrackBuilder video() {
      return builder()
          .trackId(VIDEO_TRACK_ID)
          .handler("vide")
          .timescale(24_000)
          .defaultSampleFlags(NON_SYNC_SAMPLE_FLAGS)
          .sampleEntry(HIGH_LEVEL_ONE_AVC_ENTRY);
    }

    public static TrackBuilder audio() {
      return builder()
          .trackId(AUDIO_TRACK_ID)
          .handler("soun")
          .timescale(48_000)
          .sampleEntry(AAC_LC_ENTRY);
    }

    public byte[] trak() {
      var stsd = fullBox("stsd", 0, u32(1), sampleEntry);
      return box("trak", tkhd(), box("mdia", mdhd(), hdlr(), box("minf", box("stbl", stsd))));
    }

    public byte[] trex() {
      return fullBox(
          "trex",
          0,
          u32(trackId),
          u32(1),
          u32(defaultSampleDuration),
          u32(0),
          u32(defaultSampleFlags));
    }

    private byte[] tkhd() {
      var versionAndFlags = headerVersion << 24 | TKHD_ENABLED_IN_MOVIE;
      if (headerVersion == 1) {
        return fullBox(
            "tkhd",
            versionAndFlags,
            u64(0),
            u64(0),
            u32(trackId),
            new byte[22],
            u16(alternateGroup),
            new byte[44]);
      }

      return fullBox(
          "tkhd",
          versionAndFlags,
          u32(0),
          u32(0),
          u32(trackId),
          new byte[18],
          u16(alternateGroup),
          new byte[44]);
    }

    private byte[] mdhd() {
      if (headerVersion == 1) {
        return fullBox("mdhd", VERSION_1, u64(0), u64(0), u32(timescale), u64(0), u32(0));
      }

      return fullBox("mdhd", 0, u32(0), u32(0), u32(timescale), u32(0), u32(0));
    }

    private byte[] hdlr() {
      return fullBox("hdlr", 0, u32(0), fourcc(handler), new byte[12], fourcc("name"), new byte[1]);
    }
  }

  /**
   * One {@code traf} of a {@code moof}. Optional fields left unset are omitted from the box, as a
   * muxer omits them when the flag that announces them is clear.
   */
  @Builder
  public static final class TrackFragment {

    private final int trackId;
    private final Integer defaultSampleDuration;
    private final Integer defaultSampleFlags;
    private final Long baseMediaDecodeTime;
    private final int decodeTimeVersion;
    private final int runVersion;
    private final Integer sampleCount;
    private final Integer firstSampleFlags;
    private final Integer sampleFlags;
    // Each sample's own flags, in place of one value for every sample.
    private final List<Integer> flagsOfEachSample;
    private final Integer compositionOffset;
    private final List<Integer> sampleDurations;
    // Every sample's size, one byte unless given.
    private final Integer sampleSize;

    byte[] traf(int dataOffset) {
      return box("traf", tfhd(), tfdt(), trun(dataOffset));
    }

    public int sampleBytes() {
      return samples() * sampleSize();
    }

    private int sampleSize() {
      if (sampleSize != null) {
        return sampleSize;
      }

      return SAMPLE_BYTES;
    }

    private int samples() {
      if (sampleCount != null) {
        return sampleCount;
      }

      if (sampleDurations != null) {
        return sampleDurations.size();
      }

      return 1;
    }

    private byte[] tfhd() {
      var flags = TFHD_DEFAULT_BASE_IS_MOOF;
      var fields = new ByteArrayOutputStream();
      fields.writeBytes(u32(trackId));
      if (defaultSampleDuration != null) {
        flags |= TFHD_DEFAULT_SAMPLE_DURATION;
        fields.writeBytes(u32(defaultSampleDuration));
      }

      if (defaultSampleFlags != null) {
        flags |= TFHD_DEFAULT_SAMPLE_FLAGS;
        fields.writeBytes(u32(defaultSampleFlags));
      }

      return fullBox("tfhd", flags, fields.toByteArray());
    }

    private byte[] tfdt() {
      if (baseMediaDecodeTime == null) {
        return new byte[0];
      }

      if (decodeTimeVersion == 0) {
        return fullBox("tfdt", 0, u32(baseMediaDecodeTime));
      }

      return IsoBoxes.tfdt(baseMediaDecodeTime);
    }

    private byte[] trun(int dataOffset) {
      var samples = samples();
      var flags = TRUN_DATA_OFFSET | TRUN_SAMPLE_SIZE;
      var header = new ByteArrayOutputStream();
      header.writeBytes(u32(samples));
      header.writeBytes(u32(dataOffset));
      if (firstSampleFlags != null) {
        flags |= TRUN_FIRST_SAMPLE_FLAGS;
        header.writeBytes(u32(firstSampleFlags));
      }

      if (sampleFlags != null || flagsOfEachSample != null) {
        flags |= TRUN_SAMPLE_FLAGS;
      }

      if (compositionOffset != null) {
        flags |= TRUN_SAMPLE_COMPOSITION_TIME_OFFSET;
      }

      if (sampleDurations != null) {
        flags |= TRUN_SAMPLE_DURATION;
      }

      for (var sample = 0; sample < samples; sample++) {
        header.writeBytes(sampleEntry(sample));
      }

      return fullBox("trun", runVersion << 24 | flags, header.toByteArray());
    }

    private byte[] sampleEntry(int sample) {
      var entry = new ByteArrayOutputStream();
      if (sampleDurations != null) {
        entry.writeBytes(u32(sampleDurations.get(sample)));
      }

      entry.writeBytes(u32(sampleSize()));
      if (sampleFlags != null) {
        entry.writeBytes(u32(sampleFlags));
      }

      if (flagsOfEachSample != null) {
        entry.writeBytes(u32(flagsOfEachSample.get(sample)));
      }

      if (compositionOffset == null) {
        return entry.toByteArray();
      }

      var offset = 0;
      if (sample == 0) {
        offset = compositionOffset;
      }

      entry.writeBytes(u32(offset));
      return entry.toByteArray();
    }
  }
}

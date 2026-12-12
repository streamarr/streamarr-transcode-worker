package com.streamarr.transcode.probe;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import lombok.Builder;
import lombok.Singular;

/**
 * A minimal MP4 file: ftyp, then a moov with track 1, whose movie timescale is 1,000 unless {@code
 * movieTimescale} names another, and track 2 when {@code secondTrack} describes one. With {@code
 * version1Headers}, the mvhd, tkhd and mdhd boxes use their version 1 layout with 64-bit times. A
 * track has an stsd only when {@code sampleEntries} lists entries, as {@link SyntheticSampleEntry}
 * builds them. A track with {@code mediaData} has an stco of one chunk that holds those bytes, in
 * an mdat between the ftyp and the moov, or a co64 of that chunk with {@code largeChunkOffsets}. A
 * track with a {@code largeChunkOffset} has a co64 of one chunk at that offset instead. With {@code
 * compactSampleSizes}, the sizes take fields of {@code compactFieldBits} bits in an stz2, 8 unless
 * set, and {@code compactSizeFields} replaces the fields themselves. A track writes each of its
 * {@code sampleToGroups} as an sbgp after its stss. With {@code randomAccessDescription}, an sgpd
 * that holds one 'rap ' description precedes them.
 */
@Builder
record SyntheticMp4(
    boolean largeMovieBox,
    boolean version1Headers,
    String handler,
    long mediaTimescale,
    int sampleCount,
    int sampleDuration,
    @Singular List<DurationRun> durationRuns,
    Integer sampleSizeCount,
    int sampleSize,
    boolean compactSampleSizes,
    int compositionOffsetCount,
    int compositionOffset,
    @Singular List<CompositionRun> compositionRuns,
    List<Long> syncSamples,
    @Singular List<SampleToGroup> sampleToGroups,
    boolean randomAccessDescription,
    int editListVersion,
    @Singular List<Edit> edits,
    boolean fragmented,
    SyntheticMp4 secondTrack,
    long movieTimescale,
    @Singular List<byte[]> sampleEntries,
    byte[] mediaData,
    long largeChunkOffset,
    boolean largeChunkOffsets,
    int compactFieldBits,
    byte[] compactSizeFields) {

  static final long TRACK_ID = 1;

  /** The track ID of {@code secondTrack}, whose own movie-level fields the file ignores. */
  static final long SECOND_TRACK_ID = 2;

  static final String RANDOM_ACCESS = "rap ";

  /** One elst entry; {@code rate} is a 16.16 fixed-point number. */
  record Edit(long duration, long mediaTime, int rate) {
    static final int NORMAL_RATE = 0x0001_0000;

    Edit(long duration, long mediaTime) {
      this(duration, mediaTime, NORMAL_RATE);
    }
  }

  /** One ctts entry: {@code count} samples whose composition offset is {@code offset}. */
  record CompositionRun(int count, int offset) {}

  /**
   * One stts entry: {@code count} samples that each last {@code duration} ticks. A track with runs
   * writes them in place of its single {@code sampleCount} entry.
   */
  record DurationRun(int count, int duration) {}

  /**
   * One sbgp (ISO/IEC 14496-12, 8.9.2): its version, its grouping type, and its entries in decode
   * order. A version 1 box carries a grouping type parameter of 0.
   */
  @Builder
  record SampleToGroup(int version, String groupingType, @Singular List<GroupRun> runs) {

    private byte[] box() {
      var fields = new ArrayList<byte[]>();
      fields.add(ascii(groupingType));
      if (version == 1) {
        fields.add(int32(0));
      }

      fields.add(int32(runs.size()));
      runs.forEach(run -> fields.add(concat(int32(run.count()), int32(run.descriptionIndex()))));
      return fullBox("sbgp", version, fields.toArray(byte[][]::new));
    }
  }

  /**
   * One sbgp entry: {@code count} samples whose group description index is {@code
   * descriptionIndex}, where 0 means that the samples belong to no group.
   */
  record GroupRun(int count, int descriptionIndex) {}

  byte[] bytes() {
    var fileType = box("ftyp", ascii("isom"), int32(0));
    var firstData = mediaData == null ? new byte[0] : mediaData;
    var secondData =
        secondTrack == null || secondTrack.mediaData == null ? new byte[0] : secondTrack.mediaData;
    var mediaDataBox = box("mdat", firstData, secondData);
    var firstChunk = fileType.length + 8;
    var movie = new ArrayList<byte[]>();
    movie.add(timedHeader("mvhd", movieTimescale == 0 ? 1_000 : movieTimescale));
    movie.add(trackBox(TRACK_ID, firstChunk));
    if (secondTrack != null) {
      movie.add(secondTrack.trackBox(SECOND_TRACK_ID, firstChunk + firstData.length));
    }

    if (fragmented) {
      movie.add(box("mvex", fullBox("trex", 0, new byte[20])));
    }

    var moov = concat(movie.toArray(byte[][]::new));
    return concat(
        fileType,
        firstData.length + secondData.length == 0 ? new byte[0] : mediaDataBox,
        largeMovieBox ? largeBox("moov", moov) : box("moov", moov));
  }

  private byte[] trackBox(long trackId, int chunkOffset) {
    var sampleTable = new ArrayList<byte[]>();
    if (!sampleEntries.isEmpty()) {
      sampleTable.add(
          fullBox(
              "stsd",
              0,
              int32(sampleEntries.size()),
              concat(sampleEntries.toArray(byte[][]::new))));
    }

    sampleTable.add(sampleTimeBox());
    sampleTable.add(sampleSizeBox());
    if (largeChunkOffset != 0) {
      sampleTable.add(fullBox("co64", 0, int32(1), int64(largeChunkOffset)));
    } else if (mediaData != null && largeChunkOffsets) {
      sampleTable.add(fullBox("co64", 0, int32(1), int64(chunkOffset)));
    } else if (mediaData != null) {
      sampleTable.add(fullBox("stco", 0, int32(1), int32(chunkOffset)));
    }
    if (compositionOffsetCount > 0) {
      sampleTable.add(
          fullBox("ctts", 1, int32(1), int32(compositionOffsetCount), int32(compositionOffset)));
    }

    if (!compositionRuns.isEmpty()) {
      var entries = new ArrayList<byte[]>();
      entries.add(int32(compositionRuns.size()));
      compositionRuns.forEach(run -> entries.add(concat(int32(run.count()), int32(run.offset()))));
      sampleTable.add(fullBox("ctts", 1, entries.toArray(byte[][]::new)));
    }

    if (syncSamples != null) {
      var entries = new ArrayList<byte[]>();
      entries.add(int32(syncSamples.size()));
      syncSamples.forEach(sample -> entries.add(int32(sample.intValue())));
      sampleTable.add(fullBox("stss", 0, entries.toArray(byte[][]::new)));
    }

    if (randomAccessDescription) {
      // Version 1, default length 1: one description whose leading-sample fields are 0.
      sampleTable.add(fullBox("sgpd", 1, ascii(RANDOM_ACCESS), int32(1), int32(1), new byte[] {0}));
    }

    sampleToGroups.forEach(group -> sampleTable.add(group.box()));

    var media =
        box(
            "mdia",
            timedHeader("mdhd", mediaTimescale),
            fullBox("hdlr", 0, int32(0), ascii(handler == null ? "vide" : handler), new byte[12]),
            box("minf", box("stbl", sampleTable.toArray(byte[][]::new))));
    var track = new ArrayList<byte[]>();
    track.add(
        version1Headers
            ? fullBox("tkhd", 1, int64(0), int64(0), int32((int) trackId))
            : fullBox("tkhd", 0, int32(0), int32(0), int32((int) trackId)));
    if (!edits.isEmpty()) {
      track.add(box("edts", editList()));
    }

    track.add(media);
    return box("trak", track.toArray(byte[][]::new));
  }

  static class SyntheticMp4Builder {
    SyntheticMp4Builder sampleDurations(int count, int duration) {
      return sampleCount(count).sampleDuration(duration);
    }

    /** Writes an stsz with one size for every sample; without it, each sample has size 1. */
    SyntheticMp4Builder sampleSizes(int count, int size) {
      return sampleSizeCount(count).sampleSize(size);
    }

    SyntheticMp4Builder compositionOffsets(int count, int offset) {
      return compositionOffsetCount(count).compositionOffset(offset);
    }
  }

  private byte[] sampleTimeBox() {
    if (durationRuns.isEmpty()) {
      return fullBox("stts", 0, int32(1), int32(sampleCount), int32(sampleDuration));
    }

    var entries = new ArrayList<byte[]>();
    entries.add(int32(durationRuns.size()));
    durationRuns.forEach(run -> entries.add(concat(int32(run.count()), int32(run.duration()))));
    return fullBox("stts", 0, entries.toArray(byte[][]::new));
  }

  private int totalSampleCount() {
    return durationRuns.isEmpty()
        ? sampleCount
        : durationRuns.stream().mapToInt(DurationRun::count).sum();
  }

  private byte[] sampleSizeBox() {
    var count = sampleSizeCount == null ? totalSampleCount() : sampleSizeCount;
    var size = sampleSizeCount == null ? 1 : sampleSize;
    if (compactSampleSizes) {
      // stz2: three reserved bytes, the field size, the count, then the fields.
      var bits = compactFieldBits == 0 ? 8 : compactFieldBits;
      var fields = ByteBuffer.allocate((count * bits + 7) / 8);
      for (var i = 0; i < count; i++) {
        switch (bits) {
          case 4 ->
              fields.put(i / 2, (byte) (fields.get(i / 2) | (size & 0x0F) << (i % 2 == 0 ? 4 : 0)));
          case 8 -> fields.put(i, (byte) size);
          case 16 -> fields.putShort(2 * i, (short) size);
          default -> fields.putInt(4 * i, size);
        }
      }

      return fullBox(
          "stz2",
          0,
          new byte[] {0, 0, 0, (byte) bits},
          int32(count),
          compactSizeFields == null ? fields.array() : compactSizeFields);
    }

    return fullBox("stsz", 0, int32(size), int32(count));
  }

  /** An mvhd or mdhd: creation and modification times, the timescale, then the duration. */
  private byte[] timedHeader(String type, long timescale) {
    if (version1Headers) {
      return fullBox(type, 1, int64(0), int64(0), int32((int) timescale), int64(0));
    }

    return fullBox(type, 0, int32(0), int32(0), int32((int) timescale), int32(0));
  }

  private byte[] editList() {
    var entries = new ArrayList<byte[]>();
    entries.add(int32(edits.size()));
    for (var edit : edits) {
      if (editListVersion == 1) {
        entries.add(int64(edit.duration()));
        entries.add(int64(edit.mediaTime()));
      } else {
        entries.add(int32((int) edit.duration()));
        entries.add(int32((int) edit.mediaTime()));
      }

      entries.add(int32(edit.rate()));
    }

    return fullBox("elst", editListVersion, entries.toArray(byte[][]::new));
  }

  static byte[] box(String type, byte[]... children) {
    var payload = concat(children);
    return concat(int32(payload.length + 8), ascii(type), payload);
  }

  private static byte[] largeBox(String type, byte[] payload) {
    return concat(int32(1), ascii(type), int64(payload.length + 16L), payload);
  }

  private static byte[] fullBox(String type, int version, byte[]... children) {
    return box(type, concat(new byte[] {(byte) version, 0, 0, 0}, concat(children)));
  }

  static byte[] ascii(String text) {
    return text.getBytes(StandardCharsets.ISO_8859_1);
  }

  static byte[] int32(int value) {
    return ByteBuffer.allocate(4).putInt(value).array();
  }

  private static byte[] int64(long value) {
    return ByteBuffer.allocate(8).putLong(value).array();
  }

  static byte[] concat(byte[]... parts) {
    var output = new ByteArrayOutputStream();
    for (var part : parts) {
      output.writeBytes(part);
    }

    return output.toByteArray();
  }
}

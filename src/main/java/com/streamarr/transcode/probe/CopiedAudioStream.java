package com.streamarr.transcode.probe;

import build.buf.gen.streamarr.transcode.v1.ProbeStreamInfo;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.Optional;
import lombok.NonNull;
import tools.jackson.databind.JsonNode;

/**
 * One ffprobe run reads the facts of an audio stream that a job attempt copies, and the stream's
 * first packets. {@code firstPackets} holds the packets in order, as read-only buffers.
 */
public record CopiedAudioStream(
    @NonNull ProbeStreamInfo facts, @NonNull List<ByteBuffer> firstPackets) {

  /**
   * The run reads this many packets of the stream. Opus packets of 120 samples, the shortest, then
   * hold 7,680 samples: more than 24 times the PreSkip of 312 samples that libopus writes.
   */
  static final int PACKETS_READ = 64;

  /**
   * The run may print at most this many bytes, so that hostile packets cannot fill the heap.
   * ffprobe's JSON prints about 70 bytes for each 16 bytes of a packet. The run then holds 64
   * packets of more than 100 KiB each. The longest packet of one Opus stream holds 48 frames of
   * 1,275 bytes: 61,200 bytes.
   */
  static final int MAXIMUM_OUTPUT_BYTES = 32 << 20;

  public CopiedAudioStream {
    firstPackets = List.copyOf(firstPackets);
  }

  /**
   * Returns the packets that ffprobe printed for the one stream in its output, up to the first
   * packet whose hex dump the probe cannot read.
   */
  static List<ByteBuffer> firstPacketsOf(JsonNode ffprobeOutput) {
    return ffprobeOutput
        .path("packets")
        .valueStream()
        .map(packet -> Extradata.dumped(packet.path("data").asString("")))
        .takeWhile(Optional::isPresent)
        .map(bytes -> ByteBuffer.wrap(bytes.orElseThrow()).asReadOnlyBuffer())
        .toList();
  }
}

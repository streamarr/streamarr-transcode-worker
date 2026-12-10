package com.streamarr.transcode.engine;

/** Error output of the FFmpeg that reads the source, with the framecrc of its chosen streams. */
final class FramecrcFixtures {

  /**
   * The stream mapping and the framecrc of an FFmpeg that copies the video, stream 0, and the
   * audio, stream 1. The framecrc holds records of the video alone.
   */
  static final String VIDEO_AND_AUDIO_WITH_RECORDS_OF_THE_VIDEO_ALONE =
      """
      Stream mapping:
        Stream #0:0 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
      #tb 0: 1/1000
      #tb 1: 1/48000
      0, 11960, 11960, 40, 1000, 0x0a1b2c3d
      """;

  /**
   * The stream mapping and the framecrc of an FFmpeg that copies the video, stream 0, and the
   * audio, stream 1. The framecrc holds a record of each stream.
   */
  static final String VIDEO_AND_AUDIO_WITH_A_RECORD_OF_EACH =
      """
      Stream mapping:
        Stream #0:0 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
      #tb 0: 1/1000
      #tb 1: 1/48000
      0, 11960, 11960, 40, 1000, 0x0a1b2c3d
      1, 0, 0, 1024, 4096, 0x0a1b2c3d
      """;

  /**
   * The stream mapping and the framecrc of an FFmpeg that copies the video, stream 0, and ten audio
   * streams, 1 to 10. The framecrc holds a record from 0 s of each stream except stream 10.
   */
  static final String ELEVEN_STREAMS_WITHOUT_A_RECORD_OF_STREAM_10 =
      """
      Stream mapping:
        Stream #0:0 -> #1:0 (copy)
        Stream #0:1 -> #1:1 (copy)
        Stream #0:2 -> #1:2 (copy)
        Stream #0:3 -> #1:3 (copy)
        Stream #0:4 -> #1:4 (copy)
        Stream #0:5 -> #1:5 (copy)
        Stream #0:6 -> #1:6 (copy)
        Stream #0:7 -> #1:7 (copy)
        Stream #0:8 -> #1:8 (copy)
        Stream #0:9 -> #1:9 (copy)
        Stream #0:10 -> #1:10 (copy)
      #tb 0: 1/1000
      #tb 1: 1/48000
      #tb 2: 1/48000
      #tb 3: 1/48000
      #tb 4: 1/48000
      #tb 5: 1/48000
      #tb 6: 1/48000
      #tb 7: 1/48000
      #tb 8: 1/48000
      #tb 9: 1/48000
      #tb 10: 1/48000
      0,          0,          0,       40,     1000, 0x0a1b2c3d
      1,          0,          0,     1024,     4096, 0x0a1b2c3d
      2,          0,          0,     1024,     4096, 0x0a1b2c3d
      3,          0,          0,     1024,     4096, 0x0a1b2c3d
      4,          0,          0,     1024,     4096, 0x0a1b2c3d
      5,          0,          0,     1024,     4096, 0x0a1b2c3d
      6,          0,          0,     1024,     4096, 0x0a1b2c3d
      7,          0,          0,     1024,     4096, 0x0a1b2c3d
      8,          0,          0,     1024,     4096, 0x0a1b2c3d
      9,          0,          0,     1024,     4096, 0x0a1b2c3d
      """;

  /**
   * A record of stream 10 from 0 s that follows part of a log line, "Stream #0:". The record's
   * digits then also name stream 0, as a record of stream 0 would after "Stream #0:1".
   */
  static final String RECORD_OF_STREAM_10_AFTER_A_LOG_LINE =
      "  Stream #0:10,          0,          0,     1024,     4096, 0x0a1b2c3d\n";

  private FramecrcFixtures() {}
}

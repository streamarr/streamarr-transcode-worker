package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception;
import java.io.IOException;

/** The timing of each video packet of the copy of the source, in the order the copy holds them. */
@FunctionalInterface
public interface VideoPacketTimings {

  /**
   * The next packet's timing, once the FFmpeg that copies the source has written it.
   *
   * @throws FragmentedMp4Exception when that FFmpeg's timing ended before the packet's, or cannot
   *     be read, for the named reason
   */
  VideoPacketTiming next() throws IOException;
}

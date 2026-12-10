package com.streamarr.transcode.engine;

import java.io.IOException;
import java.io.InputStream;

// An FFmpeg run that exits with success at once and whose output cannot be read.
final class UnreadableFfmpegRun extends FakeProcess {

  UnreadableFfmpegRun() {
    super(new byte[0], 0);
  }

  @Override
  public InputStream getInputStream() {
    return new InputStream() {
      @Override
      public int read() throws IOException {
        throw new IOException("The output cannot be read");
      }
    };
  }
}

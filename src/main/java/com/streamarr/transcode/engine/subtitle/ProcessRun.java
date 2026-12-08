package com.streamarr.transcode.engine.subtitle;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.function.Consumer;
import lombok.Builder;
import lombok.NonNull;

/**
 * One FFmpeg or ffprobe run of an extraction attempt.
 *
 * @param input the bytes written to standard input, which is then closed; empty to close it at once
 * @param outputLimit the most bytes of standard output the run keeps before it destroys the process
 * @param errorLines takes each line of the error output
 */
@Builder
record ProcessRun(
    @NonNull List<String> command,
    @NonNull ByteBuffer input,
    long outputLimit,
    @NonNull Consumer<String> errorLines) {}

package com.streamarr.transcode.engine;

import com.streamarr.transcode.engine.AttemptOutcome.Failed;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Exception.Reason;
import lombok.NonNull;

/** Why a producer stopped reading FFmpeg's output. */
sealed interface ReadingEnding {

  /**
   * The ending of an output refused for the exception's reason: the output ends where it cannot be
   * delivered, and a truncated output has already ended.
   */
  static ReadingEnding refused(FragmentedMp4Exception exception) {
    var failure = new Failed(ProducerFailure.of(exception.getReason()), exception.getMessage());
    if (exception.getReason() == Reason.END_OF_FILE_AFTER_FILE_TYPE) {
      return new MissingMovie(failure);
    }

    if (exception.getReason() == Reason.UNSIZED_BOX) {
      return new UnsizedBox(failure);
    }

    if (failure.reason() == ProducerFailure.TRUNCATED_OUTPUT) {
      return new TruncatedOutput(failure);
    }

    return new Abandoned(failure);
  }

  /** The output ended on a box boundary, and FFmpeg then exited cleanly. */
  record EndOfOutput() implements ReadingEnding {}

  /**
   * The output ended on a box boundary, and FFmpeg then exited with the failure, so the output
   * ended where FFmpeg stopped writing and not where the source ends.
   */
  record EndOfOutputWithFailedExit(Failed failure) implements ReadingEnding {}

  /** The output ended on a box boundary, and FFmpeg then outlived the grace period. */
  record EndOfOutputWithoutExit() implements ReadingEnding {}

  /** Every advertised segment is complete, although the source may continue. */
  record AdvertisedEnd() implements ReadingEnding {}

  /** The output ended inside a box or after a moof with no mdat. */
  record TruncatedOutput(Failed failure) implements ReadingEnding {}

  /** FFmpeg wrote a complete ftyp and no bytes of the moov. */
  record MissingMovie(@NonNull Failed failure) implements ReadingEnding {}

  /**
   * The output reached a box that declares no size, as earlier muxers wrote a partial moov for a
   * sample entry without a packet. FFmpeg may still be writing.
   */
  record UnsizedBox(Failed failure) implements ReadingEnding {}

  /** The attempt failed while FFmpeg may still be writing. */
  record Abandoned(Failed failure) implements ReadingEnding {}

  /** The attempt's outcome was decided elsewhere, by a stop or a failed delivery. */
  record Decided() implements ReadingEnding {}
}

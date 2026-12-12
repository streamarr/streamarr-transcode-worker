package com.streamarr.transcode.engine.fmp4;

import lombok.Getter;
import lombok.NonNull;

/** FFmpeg's fragmented MP4 output cannot be delivered as media segments, for a named reason. */
@Getter
public final class FragmentedMp4Exception extends RuntimeException {

  public enum Reason {
    /**
     * A box would make the initialization segment or a fragment larger than the segment cap, a
     * fragment with video would make the fragments with video of a media segment larger than it, a
     * fragment holds more samples than a media segment under it can describe, a media segment
     * rebuilt as one {@code moof} and one {@code mdat} would be larger than it, or the next box
     * does not fit the producer's budget of two caps beside what the reader holds while no delivery
     * can free room.
     */
    EXCEEDS_SEGMENT_CAP,
    /** A top-level box declares size zero, which on a pipe means it never ends. */
    UNSIZED_BOX,
    /** A box's declared size or fields do not fit the bytes that hold it. */
    MALFORMED_BOX,
    /**
     * A run's samples, where its {@code moof} places them, do not lie inside the body of the {@code
     * mdat} that follows that {@code moof}.
     */
    SAMPLE_DATA_OUTSIDE_MDAT,
    END_OF_FILE_IN_BOX_HEADER,
    END_OF_FILE_IN_BOX_BODY,
    END_OF_FILE_AFTER_FILE_TYPE,
    END_OF_FILE_AFTER_MOVIE_FRAGMENT,
    MISSING_INITIALIZATION_SEGMENT,
    MISPLACED_INITIALIZATION_SEGMENT,
    /** A top-level box other than the {@code moof} and {@code mdat} pair of the next fragment. */
    UNEXPECTED_BOX,
    MULTIPLE_VIDEO_TRACKS,
    /** The job names its audio stream, but the initialization segment declares no sound track. */
    NO_SOUND_TRACK,
    SKIPPED_SEGMENT_NUMBER,
    /**
     * A keyframe, or an audio sample, starts before the one of its track that arrived before it.
     */
    PRESENTATION_TIME_REGRESSED,
    /**
     * An audio sample arrived after the media segment whose interval holds its start was closed.
     */
    AUDIO_ARRIVED_AFTER_ITS_SEGMENT,
    /**
     * A video sample of an encoded output lasts less than half the frame duration of the rate the
     * encode forced.
     */
    SHORT_VIDEO_SAMPLE,
    /**
     * The initialization segment declares video other than the job's video decision, or video whose
     * decoder configuration record cannot be read, or the output holds content that the copy's
     * bitstream rewrites strip but the worker cannot remove, or a track that is neither video nor
     * sound.
     */
    OUTPUT_MISMATCH,
    /**
     * A copy that converts single-track Dolby Vision profile 7 to profile 8.1 met a picture whose
     * RPU it cannot convert: the sample holds no RPU or more than one, or the RPU cannot be parsed
     * or serves another profile (streamarr/streamarr-server#651).
     */
    DOLBY_VISION_CONVERSION_FAILED,
    /**
     * The timing the FFmpeg that copies the source wrote of the copy's video packets ended before
     * the timing of one of the copy's video samples.
     */
    END_OF_VIDEO_TIMING,
    /**
     * The timing the FFmpeg that copies the source wrote of the copy's video packets cannot be
     * read, runs too far ahead of the copy, or does not match a video sample of the copy: the
     * packet is a keyframe where the sample is no sync sample, or the reverse, or its duration does
     * not convert exactly into a duration of the video track.
     */
    UNUSABLE_VIDEO_TIMING,
    /**
     * An encode that reads the source from a seek opened its first media segment on a keyframe
     * after the first frame at or after that segment's start, so it lacks the pictures before that
     * keyframe (ADR 0037, seek).
     */
    FIRST_SEGMENT_OPENED_LATE
  }

  private final Reason reason;

  public FragmentedMp4Exception(@NonNull Reason reason, @NonNull String detail) {
    super(reason + ": " + detail);
    this.reason = reason;
  }

  static FragmentedMp4Exception malformed(String detail) {
    return new FragmentedMp4Exception(Reason.MALFORMED_BOX, detail);
  }
}

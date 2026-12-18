package com.streamarr.transcode.worker;

import build.buf.gen.streamarr.transcode.v1.JobAttemptFailure;
import build.buf.gen.streamarr.transcode.v1.VariantJob;
import com.streamarr.transcode.engine.SegmentMemoryBudget;
import lombok.NonNull;

// Encodes share the slots' memory and copies their own, so a copy never waits for room that
// only an encode can free.
final class AttemptAdmission {

  // The heap that the worker keeps for everything besides FFmpeg's output.
  private static final long HEAP_RESERVE_BYTES = 512L * 1024 * 1024;

  private final Limit encodes;
  private final Limit copies;

  AttemptAdmission(int slots, long maximumHeapBytes) {
    encodes =
        new Limit(
            slots,
            SegmentMemoryBudget.forSlots(slots),
            JobAttemptFailure.JOB_ATTEMPT_FAILURE_ENCODE_CAP_REACHED);
    var maximumCopies = copiesWithin(maximumHeapBytes, slots);
    copies =
        new Limit(
            maximumCopies,
            SegmentMemoryBudget.forCopies(maximumCopies),
            JobAttemptFailure.JOB_ATTEMPT_FAILURE_COPY_CAP_REACHED);
  }

  // Copies hold FFmpeg's output in the heap, beside the encodes' memory and the reserve.
  private static int copiesWithin(long heapBytes, int slots) {
    var copyBytes = heapBytes - HEAP_RESERVE_BYTES - slots * SegmentMemoryBudget.PRODUCER_BYTES;
    return Math.clamp(copyBytes / SegmentMemoryBudget.PRODUCER_BYTES, 0, Integer.MAX_VALUE);
  }

  Limit forWork(@NonNull VideoWork work) {
    return switch (work) {
      case COPY -> copies;
      case ENCODE -> encodes;
    };
  }

  record Limit(
      int capacity,
      @NonNull SegmentMemoryBudget memoryBudget,
      @NonNull JobAttemptFailure refusal) {}

  enum VideoWork {
    COPY,
    ENCODE;

    // Admission checks every non-copy against the slots before mapping rejects an unknown mode.
    // Only a known video encode requires a preset and frame rate.
    static VideoWork of(@NonNull VariantJob job) {
      return WorkerVariantJobMapper.copiesVideo(job) ? COPY : ENCODE;
    }

    String plural() {
      return switch (this) {
        case COPY -> "copies";
        case ENCODE -> "encodes";
      };
    }
  }
}

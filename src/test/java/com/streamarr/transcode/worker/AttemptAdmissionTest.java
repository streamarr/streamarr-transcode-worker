package com.streamarr.transcode.worker;

import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.variantJobBuilder;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.TranscodeMode;
import com.streamarr.transcode.engine.SegmentMemoryBudget;
import com.streamarr.transcode.worker.AttemptAdmission.VideoWork;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Attempt Admission Tests")
class AttemptAdmissionTest {

  @Test
  @DisplayName("Should share the same segment budget only when the jobs do the same video work")
  void shouldShareTheSameSegmentBudgetOnlyWhenTheJobsDoTheSameVideoWork() {
    var admission = new AttemptAdmission(2, 1536L * 1024 * 1024);

    var copies = budgetFor(admission, TranscodeMode.TRANSCODE_MODE_REMUX);
    var encodes = budgetFor(admission, TranscodeMode.TRANSCODE_MODE_VIDEO_TRANSCODE);

    assertThat(copies).isNotSameAs(encodes);
    assertThat(budgetFor(admission, TranscodeMode.TRANSCODE_MODE_AUDIO_TRANSCODE)).isSameAs(copies);
    assertThat(budgetFor(admission, TranscodeMode.TRANSCODE_MODE_FULL_TRANSCODE)).isSameAs(encodes);
  }

  private static SegmentMemoryBudget budgetFor(AttemptAdmission admission, TranscodeMode mode) {
    var job = variantJobBuilder(mode).build();
    return admission.forWork(VideoWork.of(job)).memoryBudget();
  }
}

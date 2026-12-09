package com.streamarr.transcode.worker;

import static com.streamarr.transcode.protocol.ProtoUuid.toProto;
import static com.streamarr.transcode.worker.support.WorkerProbeFixtures.workerBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.extractionRequestBuilder;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.startExtraction;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.streamTrack;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleExtractor;
import static com.streamarr.transcode.worker.support.WorkerSubtitleFixtures.subtitleLimits;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionRequest;
import build.buf.gen.streamarr.transcode.v1.EstablishWorkerSessionResponse;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptRequest;
import build.buf.gen.streamarr.transcode.v1.ReportSubtitleExtractionAttemptResponse;
import build.buf.gen.streamarr.transcode.v1.SubtitleExtractionRequest;
import build.buf.gen.streamarr.transcode.v1.TranscodeWorkerServiceGrpc;
import build.buf.gen.streamarr.transcode.v1.Uuid;
import com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools;
import com.streamarr.transcode.worker.support.ControlPlaneServer;
import com.streamarr.transcode.worker.support.ReceivedSubtitleReport;
import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@Tag("IntegrationTest")
@DisplayName("Transcode Worker Subtitle Report Integration Tests")
@Timeout(value = 1, unit = TimeUnit.MINUTES)
class TranscodeWorkerSubtitleReportIT {

  // The server accepts at most 128 KiB in one message of every call.
  private static final int INBOUND_MESSAGE_LIMIT_BYTES = 131_072;

  // The data length limit that the server states.
  private static final int DATA_LENGTH_LIMIT_BYTES = 65_536;

  private static final int WEBVTT = 1;

  private static final String STREAMS =
      """
      {"streams": [
        {"index": 0, "codec_name": "h264", "codec_type": "video"},
        {"index": 1, "codec_name": "webvtt", "codec_type": "subtitle"}
      ]}
      """;

  @TempDir Path root;

  @Test
  @DisplayName(
      "Should deliver a document larger than 128 KiB whole, in several chunks, when the control"
          + " plane accepts at most 131,072 bytes in one message")
  void shouldDeliverADocumentLargerThan128KibWholeWhenTheControlPlaneAccepts128KibAMessage()
      throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
    var cue = "00:01.000 --> 00:02.000\n" + "a".repeat(1000) + "\n";
    var document = "WEBVTT\n\n" + String.join("\n", Collections.nCopies(300, cue));
    var tools = new ScriptedSubtitleTools().probing(STREAMS).document(WEBVTT, utf8(document));
    var request = extractionRequestBuilder().addTracks(streamTrack(WEBVTT));
    var service = ExtractingService.answering(request);

    try (var server =
            ControlPlaneServer.withInboundMessageLimit(service, INBOUND_MESSAGE_LIMIT_BYTES);
        var worker =
            workerBuilder(root).subtitleExtractor(subtitleExtractor(tools.launcher())).build()) {
      server.start();
      worker.start("localhost", server.port());

      var received = service.report.get();

      var documents = ReceivedSubtitleReport.of(received).documents();
      assertThat(documents).hasSize(1);
      assertThat(documents.getFirst().content().size()).isGreaterThan(INBOUND_MESSAGE_LIMIT_BYTES);
      assertThat(documents.getFirst().text()).isEqualTo(document);
      assertThat(received)
          .filteredOn(ReportSubtitleExtractionAttemptRequest::hasData)
          .hasSizeGreaterThan(2)
          .allSatisfy(
              chunk -> assertThat(chunk.getData().size()).isBetween(1, DATA_LENGTH_LIMIT_BYTES));
    }
  }

  @ParameterizedTest(name = "{0}")
  @EnumSource(
      value = Status.Code.class,
      names = {"RESOURCE_EXHAUSTED", "INVALID_ARGUMENT"})
  @DisplayName(
      "Should send one event and open no second report call when the control plane ends the report"
          + " call with a status but OK")
  void shouldSendOneEventAndOpenNoSecondReportCallWhenTheControlPlaneEndsTheReportCallWithAStatus(
      Status.Code code) throws Exception {
    Files.createFile(root.resolve("movie.mkv"));
    var tools =
        new ScriptedSubtitleTools()
            .probing(STREAMS)
            .document(WEBVTT, utf8("WEBVTT\n\n00:01.000 --> 00:02.000\nOne\n"));
    var request = extractionRequestBuilder().addTracks(streamTrack(WEBVTT));
    var service = ExtractingService.endingReportCallsWith(request, code.toStatus());

    try (var server =
            ControlPlaneServer.withInboundMessageLimit(service, INBOUND_MESSAGE_LIMIT_BYTES);
        var worker =
            workerBuilder(root).subtitleExtractor(subtitleExtractor(tools.launcher())).build()) {
      server.start();
      worker.start("localhost", server.port());

      assertThat(service.endedWithoutReport.get())
          .isEqualTo(request.getSubtitleExtractionAttemptId());
      assertThat(service.reportCalls).hasValue(1);
    }
  }

  private static byte[] utf8(String text) {
    return text.getBytes(UTF_8);
  }

  // Accepts the worker session with the server's limits, starts the extraction at once and
  // receives its report call, which it answers with the bytes of the call's chunks or ends with a
  // status at its first message.
  private static final class ExtractingService
      extends TranscodeWorkerServiceGrpc.TranscodeWorkerServiceImplBase {

    private final SubtitleExtractionRequest.Builder request;
    private final Optional<Status> ending;
    private final CompletableFuture<List<ReportSubtitleExtractionAttemptRequest>> report =
        new CompletableFuture<>();
    private final CompletableFuture<Uuid> endedWithoutReport = new CompletableFuture<>();
    private final AtomicInteger reportCalls = new AtomicInteger();

    private ExtractingService(SubtitleExtractionRequest.Builder request, Optional<Status> ending) {
      this.request = request;
      this.ending = ending;
    }

    static ExtractingService answering(SubtitleExtractionRequest.Builder request) {
      return new ExtractingService(request, Optional.empty());
    }

    static ExtractingService endingReportCallsWith(
        SubtitleExtractionRequest.Builder request, Status status) {
      return new ExtractingService(request, Optional.of(status));
    }

    @Override
    public StreamObserver<EstablishWorkerSessionRequest> establishWorkerSession(
        StreamObserver<EstablishWorkerSessionResponse> responseObserver) {
      return new StreamObserver<>() {
        @Override
        public void onNext(EstablishWorkerSessionRequest event) {
          if (event.hasSubtitleExtractionAttemptEndedWithoutReport()) {
            endedWithoutReport.complete(
                event
                    .getSubtitleExtractionAttemptEndedWithoutReport()
                    .getSubtitleExtractionAttemptId());
            return;
          }

          if (!event.hasRegistration()) {
            return;
          }

          responseObserver.onNext(
              EstablishWorkerSessionResponse.newBuilder()
                  .setSessionAccepted(
                      subtitleLimits().setWorkerSessionId(toProto(UUID.randomUUID())))
                  .build());
          responseObserver.onNext(startExtraction(event.getRegistration().getWorker(), request));
        }

        @Override
        public void onError(Throwable failure) {
          report.completeExceptionally(failure);
        }

        @Override
        public void onCompleted() {
          responseObserver.onCompleted();
        }
      };
    }

    @Override
    public StreamObserver<ReportSubtitleExtractionAttemptRequest> reportSubtitleExtractionAttempt(
        StreamObserver<ReportSubtitleExtractionAttemptResponse> responses) {
      reportCalls.incrementAndGet();
      return new StreamObserver<>() {
        private final List<ReportSubtitleExtractionAttemptRequest> frames = new ArrayList<>();
        private boolean ended;

        @Override
        public void onNext(ReportSubtitleExtractionAttemptRequest frame) {
          if (ended) {
            return;
          }

          frames.add(frame);
          ending.ifPresent(this::end);
        }

        private void end(Status status) {
          ended = true;
          responses.onError(status.asRuntimeException());
        }

        @Override
        public void onError(Throwable failure) {
          report.completeExceptionally(failure);
        }

        @Override
        public void onCompleted() {
          if (ended) {
            return;
          }

          responses.onNext(
              ReportSubtitleExtractionAttemptResponse.newBuilder()
                  .setSubtitleExtractionAttemptId(
                      frames.getFirst().getMetadata().getSubtitleExtractionAttemptId())
                  .setAcceptedLengthBytes(
                      frames.stream().mapToLong(frame -> frame.getData().size()).sum())
                  .build());
          responses.onCompleted();
          report.complete(List.copyOf(frames));
        }
      };
    }
  }
}

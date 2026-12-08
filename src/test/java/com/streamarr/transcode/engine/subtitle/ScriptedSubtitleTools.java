package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.fakes.EndlessOutputProcess;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Stands in for ffprobe and FFmpeg in a subtitle extraction by the kind of command each launch has:
 * the probe, a pass, a track's document from the carrier, or its conversion to WebVTT. A track's
 * document and conversion are scripted by the media stream that the track reads.
 */
final class ScriptedSubtitleTools implements ScriptedProcessLauncher.CommandScript {

  static final String FFMPEG = "/opt/ffmpeg/bin/ffmpeg";
  static final String FFPROBE = "/opt/ffmpeg/bin/ffprobe";

  private static final List<String> CARRIER_INPUT = List.of("-f", "matroska", "-i", "pipe:0");
  private static final List<String> STANDARD_INPUT = List.of("-i", "pipe:0");

  private Supplier<ScriptedProcess> probe = () -> failing(1, "ffprobe was not scripted");
  private final Deque<ScriptedProcess> passes = new ArrayDeque<>();
  private final Map<Integer, ScriptedProcess.ScriptedProcessBuilder> documents = new HashMap<>();
  private final Map<Integer, ScriptedProcess.ScriptedProcessBuilder> conversions = new HashMap<>();
  private final List<ScriptedProcess> passProcesses = new ArrayList<>();
  private final Map<Integer, ScriptedProcess> documentProcesses = new HashMap<>();
  private final Map<Integer, ScriptedProcess> conversionProcesses = new HashMap<>();
  private List<Integer> carrierStreams = List.of();
  private int lastDocumentStream = -1;

  /** ffprobe lists the streams of the media file. */
  ScriptedSubtitleTools probing(String streamsJson) {
    probe = () -> ScriptedProcess.builder().output(utf8(streamsJson)).build();
    return this;
  }

  /** The probe, as the test builds it. */
  ScriptedSubtitleTools probe(ScriptedProcess process) {
    probe = () -> process;
    return this;
  }

  /** ffprobe fails with the error output, writing the empty object it writes on a failure. */
  ScriptedSubtitleTools probeFailing(String errorOutput) {
    probe = () -> failing(1, errorOutput);
    return this;
  }

  /**
   * The next pass fails with the error output; a pass not scripted writes a carrier and exits 0.
   */
  ScriptedSubtitleTools passFailing(String errorOutput) {
    passes.add(failing(1, errorOutput));
    return this;
  }

  /** The next pass exits 0 with the error output, as a pass whose decoder rejected cues. */
  ScriptedSubtitleTools passWritingErrors(String errorOutput) {
    passes.add(carrierBuilder(passes.size() + 1).stderr(errorOutput).build());
    return this;
  }

  /** The next pass, as the test builds it. */
  ScriptedSubtitleTools pass(ScriptedProcess process) {
    passes.add(process);
    return this;
  }

  /** The document that FFmpeg's muxer writes for the media stream's track. */
  ScriptedSubtitleTools document(int streamIndex, byte[] document) {
    return document(streamIndex, readingInput().output(document));
  }

  ScriptedSubtitleTools document(int streamIndex, ScriptedProcess.ScriptedProcessBuilder process) {
    documents.put(streamIndex, process);
    return this;
  }

  /** The WebVTT document that FFmpeg's conversion writes for the media stream's track. */
  ScriptedSubtitleTools conversion(int streamIndex, String webVtt) {
    return conversion(streamIndex, readingInput().output(utf8(webVtt)));
  }

  ScriptedSubtitleTools conversion(
      int streamIndex, ScriptedProcess.ScriptedProcessBuilder process) {
    conversions.put(streamIndex, process);
    return this;
  }

  ScriptedProcessLauncher launcher() {
    return ScriptedProcessLauncher.forCommands(this);
  }

  /** A launcher whose runs of the kind write without end until destroyed; the rest are scripted. */
  ProcessLauncher launcherWritingWithoutEnd(Run kind, EndlessOutputProcess process) {
    return launcherStarting(kind, process);
  }

  /** A launcher that starts the process for the runs of the kind; the rest are scripted. */
  ProcessLauncher launcherStarting(Run kind, Process process) {
    var scripted = launcher();
    return (command, attemptId) ->
        Run.of(command) == kind ? process : scripted.launch(command, attemptId);
  }

  /** A process that reads its whole standard input and exits 0 once it has written its output. */
  static ScriptedProcess.ScriptedProcessBuilder readingInput() {
    return ScriptedProcess.builder()
        .output(new byte[0])
        .readsMediaFromStdin(true)
        .exitTiming(ExitTiming.AT_END_OF_INPUT);
  }

  /** The carrier that the pass with this number writes when it is not scripted otherwise. */
  static String carrier(int passNumber) {
    return "Matroska carrier of pass " + passNumber;
  }

  List<ScriptedProcess> passProcesses() {
    return List.copyOf(passProcesses);
  }

  ScriptedProcess documentProcess(int streamIndex) {
    assertThat(documentProcesses).as("document runs by media stream").containsKey(streamIndex);
    return documentProcesses.get(streamIndex);
  }

  ScriptedProcess conversionProcess(int streamIndex) {
    assertThat(conversionProcesses).as("conversion runs by media stream").containsKey(streamIndex);
    return conversionProcesses.get(streamIndex);
  }

  @Override
  public ScriptedProcess launch(List<String> command, UUID attemptId) {
    return switch (Run.of(command)) {
      case PROBE -> probe.get();
      case PASS -> launchPass(command);
      case DOCUMENT -> launchDocument(command);
      case CONVERSION -> launchConversion();
    };
  }

  private ScriptedProcess launchPass(List<String> command) {
    carrierStreams = mappedStreams(command, "0:");
    var process =
        passes.isEmpty() ? carrierBuilder(passProcesses.size() + 1).build() : passes.poll();
    passProcesses.add(process);
    return process;
  }

  private ScriptedProcess launchDocument(List<String> command) {
    var outputs = mappedStreams(command, "0:");
    assertThat(outputs).as("carrier streams mapped by %s", command).hasSize(1);
    lastDocumentStream = carrierStreams.get(outputs.getFirst());
    var process = scripted(documents, lastDocumentStream, "document").build();
    documentProcesses.put(lastDocumentStream, process);
    return process;
  }

  private ScriptedProcess launchConversion() {
    var process = scripted(conversions, lastDocumentStream, "conversion").build();
    conversionProcesses.put(lastDocumentStream, process);
    return process;
  }

  private static ScriptedProcess.ScriptedProcessBuilder scripted(
      Map<Integer, ScriptedProcess.ScriptedProcessBuilder> scripts, int stream, String kind) {
    assertThat(scripts).as("%s scripts by media stream", kind).containsKey(stream);
    return scripts.get(stream);
  }

  private static List<Integer> mappedStreams(List<String> command, String inputPrefix) {
    var streams = new ArrayList<Integer>();
    for (var at = 0; at + 1 < command.size(); at++) {
      var value = command.get(at + 1);
      if (command.get(at).equals("-map") && value.startsWith(inputPrefix)) {
        streams.add(Integer.parseInt(value.substring(inputPrefix.length())));
      }
    }

    return streams;
  }

  private static ScriptedProcess.ScriptedProcessBuilder carrierBuilder(int passNumber) {
    return ScriptedProcess.builder().output(utf8(carrier(passNumber)));
  }

  /** The kinds of process that an extraction runs. */
  enum Run {
    PROBE,
    PASS,
    DOCUMENT,
    CONVERSION;

    static Run of(List<String> command) {
      if (command.contains(FFPROBE)) {
        return PROBE;
      }

      if (command.contains("-start_at_zero")) {
        return PASS;
      }

      if (Collections.indexOfSubList(command, CARRIER_INPUT) >= 0) {
        return DOCUMENT;
      }

      if (Collections.indexOfSubList(command, STANDARD_INPUT) >= 0) {
        return CONVERSION;
      }

      throw new AssertionError("Unexpected command " + command);
    }
  }

  private static ScriptedProcess failing(int exitCode, String errorOutput) {
    return ScriptedProcess.builder()
        .output(utf8("{\n\n}\n"))
        .exitCode(exitCode)
        .stderr(errorOutput)
        .build();
  }
}

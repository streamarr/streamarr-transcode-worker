package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.SubtitleBytes.utf8;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.ProcessLauncher;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.MediaStream;
import com.streamarr.transcode.engine.subtitle.SubtitleSource.SubtitleFile;
import com.streamarr.transcode.fakes.EndlessOutputProcess;
import com.streamarr.transcode.fakes.ScriptedProcess;
import com.streamarr.transcode.fakes.ScriptedProcess.ExitTiming;
import com.streamarr.transcode.fakes.ScriptedProcessLauncher;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Stands in for ffprobe and FFmpeg in a subtitle extraction by the kind of command each launch has:
 * a probe, a pass, a track's document from the carrier or from a subtitle file, its conversion to
 * WebVTT, or a font's dump. A track's document and conversion are scripted by the track's source: a
 * media stream or a subtitle file.
 */
public final class ScriptedSubtitleTools implements ScriptedProcessLauncher.CommandScript {

  public static final String FFMPEG = "/opt/ffmpeg/bin/ffmpeg";
  public static final String FFPROBE = "/opt/ffmpeg/bin/ffprobe";

  private static final List<String> CARRIER_INPUT = List.of("-f", "matroska", "-i", "pipe:0");
  private static final List<String> STANDARD_INPUT = List.of("-i", "pipe:0");
  private static final String DUMP_ATTACHMENT = "-dump_attachment:";

  private Supplier<ScriptedProcess> probe = () -> failing(1, "ffprobe was not scripted");
  private final Map<Path, Supplier<ScriptedProcess>> fileProbes = new HashMap<>();
  // Unscripted, the listing of attachments is the media file's own listing, which holds them.
  private Optional<Supplier<ScriptedProcess>> attachmentProbe = Optional.empty();
  private final Deque<ScriptedProcess> passes = new ArrayDeque<>();
  private final Map<SubtitleSource, ScriptedProcess.ScriptedProcessBuilder> documents =
      new HashMap<>();
  private final Map<SubtitleSource, ScriptedProcess.ScriptedProcessBuilder> conversions =
      new HashMap<>();
  private final Map<Integer, ScriptedProcess.ScriptedProcessBuilder> fonts = new HashMap<>();
  private final List<ScriptedProcess> passProcesses = new ArrayList<>();
  private final Map<SubtitleSource, ScriptedProcess> documentProcesses = new HashMap<>();
  private final Map<SubtitleSource, ScriptedProcess> conversionProcesses = new HashMap<>();
  private final Map<Integer, ScriptedProcess> fontProcesses = new HashMap<>();
  private final List<EndlessOutputProcess> endlessProcesses = new ArrayList<>();
  private List<Integer> carrierStreams = List.of();
  private Optional<SubtitleSource> lastDocumentSource = Optional.empty();

  /** ffprobe lists the streams of the media file. */
  public ScriptedSubtitleTools probing(String streamsJson) {
    probe = () -> listing(streamsJson);
    return this;
  }

  /** ffprobe lists the streams of the subtitle file. */
  public ScriptedSubtitleTools probing(Path subtitleFile, String streamsJson) {
    fileProbes.put(subtitleFile, () -> listing(streamsJson));
    return this;
  }

  /** The probe of the media file, as the test builds it. */
  ScriptedSubtitleTools probe(ScriptedProcess process) {
    probe = () -> process;
    return this;
  }

  /** The probe of the subtitle file, as the test builds it. */
  ScriptedSubtitleTools probe(Path subtitleFile, ScriptedProcess process) {
    fileProbes.put(subtitleFile, () -> process);
    return this;
  }

  /** The listing of the media file's attachments, as the test builds it. */
  ScriptedSubtitleTools attachmentProbe(ScriptedProcess process) {
    attachmentProbe = Optional.of(() -> process);
    return this;
  }

  /** ffprobe fails on the media file with the error output, writing the empty object it writes. */
  ScriptedSubtitleTools probeFailing(String errorOutput) {
    probe = () -> failing(1, errorOutput);
    return this;
  }

  /** ffprobe fails on the subtitle file with the error output. */
  ScriptedSubtitleTools probeFailing(Path subtitleFile, String errorOutput) {
    fileProbes.put(subtitleFile, () -> failing(1, errorOutput));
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
  public ScriptedSubtitleTools passWritingErrors(String errorOutput) {
    passes.add(carrierBuilder(passes.size() + 1).stderr(errorOutput).build());
    return this;
  }

  /** The next pass, as the test builds it. */
  ScriptedSubtitleTools pass(ScriptedProcess process) {
    passes.add(process);
    return this;
  }

  /** The document that FFmpeg's muxer writes for the media stream's track. */
  public ScriptedSubtitleTools document(int streamIndex, byte[] document) {
    return document(streamIndex, readingInput().output(document));
  }

  ScriptedSubtitleTools document(int streamIndex, ScriptedProcess.ScriptedProcessBuilder process) {
    documents.put(new MediaStream(streamIndex), process);
    return this;
  }

  /** The document that FFmpeg's muxer writes for the subtitle file's first subtitle stream. */
  public ScriptedSubtitleTools fileDocument(Path subtitleFile, byte[] document) {
    return fileDocument(subtitleFile, ScriptedProcess.builder().output(document));
  }

  ScriptedSubtitleTools fileDocument(
      Path subtitleFile, ScriptedProcess.ScriptedProcessBuilder process) {
    documents.put(fileSource(subtitleFile), process);
    return this;
  }

  /** The WebVTT document that FFmpeg's conversion writes for the media stream's track. */
  public ScriptedSubtitleTools conversion(int streamIndex, String webVtt) {
    return conversion(streamIndex, readingInput().output(utf8(webVtt)));
  }

  ScriptedSubtitleTools conversion(
      int streamIndex, ScriptedProcess.ScriptedProcessBuilder process) {
    conversions.put(new MediaStream(streamIndex), process);
    return this;
  }

  /** The WebVTT document that FFmpeg's conversion writes for the subtitle file's track. */
  public ScriptedSubtitleTools fileConversion(Path subtitleFile, String webVtt) {
    conversions.put(fileSource(subtitleFile), readingInput().output(utf8(webVtt)));
    return this;
  }

  /** The bytes that FFmpeg dumps for the media file's attachment stream. */
  public ScriptedSubtitleTools font(int attachmentIndex, byte[] content) {
    return font(attachmentIndex, ScriptedProcess.builder().output(content));
  }

  ScriptedSubtitleTools font(int attachmentIndex, ScriptedProcess.ScriptedProcessBuilder process) {
    fonts.put(attachmentIndex, process);
    return this;
  }

  public ScriptedProcessLauncher launcher() {
    return ScriptedProcessLauncher.forCommands(this);
  }

  /** A launcher whose runs of the kind write without end until destroyed; the rest are scripted. */
  ProcessLauncher launcherWritingWithoutEnd(Run kind) {
    return launching(kind, this::writingWithoutEnd);
  }

  /** A launcher that starts the process for the runs of the kind; the rest are scripted. */
  ProcessLauncher launcherStarting(Run kind, Process process) {
    return launching(kind, () -> process);
  }

  private ProcessLauncher launching(Run kind, Supplier<Process> processes) {
    var scripted = launcher();
    return (command, attemptId) ->
        Run.of(command) == kind ? processes.get() : scripted.launch(command, attemptId);
  }

  /** The runs that wrote without end, in the order they were launched. */
  List<EndlessOutputProcess> endlessProcesses() {
    return List.copyOf(endlessProcesses);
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
    return launched(documentProcesses, new MediaStream(streamIndex), "document");
  }

  ScriptedProcess fileDocumentProcess(Path subtitleFile) {
    return launched(documentProcesses, fileSource(subtitleFile), "document");
  }

  ScriptedProcess conversionProcess(int streamIndex) {
    return launched(conversionProcesses, new MediaStream(streamIndex), "conversion");
  }

  ScriptedProcess fontProcess(int attachmentIndex) {
    assertThat(fontProcesses).as("font dumps by attachment stream").containsKey(attachmentIndex);
    return fontProcesses.get(attachmentIndex);
  }

  @Override
  public ScriptedProcess launch(List<String> command, UUID attemptId) {
    return switch (Run.of(command)) {
      case PROBE -> fileProbes.getOrDefault(Path.of(command.getLast()), probe).get();
      case ATTACHMENT_PROBE -> attachmentProbe.orElse(probe).get();
      case PASS -> launchPass(command);
      case FONT_DUMP -> launchFont(command);
      case DOCUMENT -> launchCarrierDocument(command);
      case CONVERSION -> launchConversion();
      case FILE_DOCUMENT ->
          launchDocument(fileSource(Path.of(command.get(command.indexOf("-i") + 1))));
    };
  }

  private EndlessOutputProcess writingWithoutEnd() {
    var process = new EndlessOutputProcess(_ -> "x".repeat(1023));
    endlessProcesses.add(process);
    return process;
  }

  private ScriptedProcess launchPass(List<String> command) {
    carrierStreams = mappedStreams(command, "0:");
    var process =
        passes.isEmpty() ? carrierBuilder(passProcesses.size() + 1).build() : passes.poll();
    passProcesses.add(process);
    return process;
  }

  private ScriptedProcess launchFont(List<String> command) {
    var dump =
        command.stream().filter(argument -> argument.startsWith(DUMP_ATTACHMENT)).findFirst();
    var attachmentIndex = Integer.parseInt(dump.orElseThrow().substring(DUMP_ATTACHMENT.length()));
    assertThat(fonts).as("font dumps by attachment stream").containsKey(attachmentIndex);
    var process = fonts.get(attachmentIndex).build();
    fontProcesses.put(attachmentIndex, process);
    return process;
  }

  private ScriptedProcess launchCarrierDocument(List<String> command) {
    var outputs = mappedStreams(command, "0:");
    assertThat(outputs).as("carrier streams mapped by %s", command).hasSize(1);
    return launchDocument(new MediaStream(carrierStreams.get(outputs.getFirst())));
  }

  private ScriptedProcess launchDocument(SubtitleSource source) {
    lastDocumentSource = Optional.of(source);
    var process = scripted(documents, source, "document").build();
    documentProcesses.put(source, process);
    return process;
  }

  private ScriptedProcess launchConversion() {
    assertThat(lastDocumentSource).as("a document run before the conversion").isPresent();
    var source = lastDocumentSource.get();
    var process = scripted(conversions, source, "conversion").build();
    conversionProcesses.put(source, process);
    return process;
  }

  private static ScriptedProcess.ScriptedProcessBuilder scripted(
      Map<SubtitleSource, ScriptedProcess.ScriptedProcessBuilder> scripts,
      SubtitleSource source,
      String kind) {
    assertThat(scripts).as("%s scripts by track source", kind).containsKey(source);
    return scripts.get(source);
  }

  private static ScriptedProcess launched(
      Map<SubtitleSource, ScriptedProcess> processes, SubtitleSource source, String kind) {
    assertThat(processes).as("%s runs by track source", kind).containsKey(source);
    return processes.get(source);
  }

  private static SubtitleSource fileSource(Path subtitleFile) {
    return new SubtitleFile(Optional.of(subtitleFile));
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

  private static ScriptedProcess listing(String streamsJson) {
    return ScriptedProcess.builder().output(utf8(streamsJson)).build();
  }

  private static ScriptedProcess.ScriptedProcessBuilder carrierBuilder(int passNumber) {
    return ScriptedProcess.builder().output(utf8(carrier(passNumber)));
  }

  /** The kinds of process that an extraction runs. */
  enum Run {
    PROBE,
    ATTACHMENT_PROBE,
    PASS,
    FONT_DUMP,
    DOCUMENT,
    CONVERSION,
    FILE_DOCUMENT;

    static Run of(List<String> command) {
      if (command.contains(FFPROBE)) {
        return command.contains("-select_streams") ? ATTACHMENT_PROBE : PROBE;
      }

      if (command.contains("-start_at_zero")) {
        return PASS;
      }

      if (command.stream().anyMatch(argument -> argument.startsWith(DUMP_ATTACHMENT))) {
        return FONT_DUMP;
      }

      if (Collections.indexOfSubList(command, CARRIER_INPUT) >= 0) {
        return DOCUMENT;
      }

      if (Collections.indexOfSubList(command, STANDARD_INPUT) >= 0) {
        return CONVERSION;
      }

      if (command.contains("-i")) {
        return FILE_DOCUMENT;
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

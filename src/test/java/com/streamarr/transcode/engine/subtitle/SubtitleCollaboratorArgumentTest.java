package com.streamarr.transcode.engine.subtitle;

import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFMPEG;
import static com.streamarr.transcode.engine.subtitle.ScriptedSubtitleTools.FFPROBE;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.ATTEMPT_ID;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.MEDIA;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.limits;
import static com.streamarr.transcode.engine.subtitle.SubtitleExtractionFixtures.track;
import static org.assertj.core.api.Assertions.assertThatNullPointerException;

import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

@Tag("UnitTest")
@DisplayName("Subtitle Collaborator Argument Tests")
class SubtitleCollaboratorArgumentTest {

  private static final Path SUBTITLE_FILE = MEDIA.resolveSibling("Synthetic (2026).en.srt");

  // Lombok's whole message, because the JDK's message for a dereferenced null names the variable
  // as well.
  @ParameterizedTest(name = "{0}")
  @MethodSource("callsLackingARequiredArgument")
  @DisplayName("Should refuse a collaborator's call when it lacks a required argument")
  void shouldRefuseACollaboratorsCallWhenItLacksARequiredArgument(
      String call, String argument, ThrowingCallable calling) {
    assertThatNullPointerException()
        .isThrownBy(calling)
        .withMessage("%s is marked non-null but is null", argument);
  }

  // Empty lists keep each later argument unread, so only the guard can refuse it.
  static Stream<Arguments> callsLackingARequiredArgument() {
    var processes = new ExtractionProcesses(new ScriptedSubtitleTools().launcher(), ATTEMPT_ID);
    var commands = new SubtitleCommands(FFMPEG, FFPROBE);
    var probe = new FileProbe(processes, commands);
    var fonts = new FontReads(processes, commands);
    var limits = limits().build();
    var documents = new TrackDocuments(processes, commands, limits);
    var files = new SubtitleFiles(probe, documents);
    var gated = new GatedTrack(0, 0, track(0).build(), SubtitleCodec.SUBRIP);
    return Stream.of(
        lacking("FileProbe", "processes", () -> new FileProbe(null, commands)),
        lacking("FileProbe", "commands", () -> new FileProbe(processes, null)),
        lacking("FileProbe.probe", "file", () -> probe.probe(null)),
        lacking("FileProbe.attachments", "file", () -> probe.attachments(null)),
        lacking("FontReads", "processes", () -> new FontReads(null, commands)),
        lacking("FontReads", "commands", () -> new FontReads(processes, null)),
        lacking("FontReads.read", "media", () -> fonts.read(null, List.of(), limits)),
        lacking("FontReads.read", "streams", () -> fonts.read(MEDIA, null, limits)),
        lacking("FontReads.read", "limits", () -> fonts.read(MEDIA, List.of(), null)),
        lacking(
            "SubtitleCommands.subtitleFileDocument",
            "file",
            () -> commands.subtitleFileDocument(null, 0, SubtitleCodec.SUBRIP)),
        lacking(
            "SubtitleCommands.subtitleFileDocument",
            "codec",
            () -> commands.subtitleFileDocument(SUBTITLE_FILE, 0, null)),
        lacking("SubtitleCommands.fontDump", "media", () -> commands.fontDump(null, 3)),
        lacking("SubtitleCommands.attachmentProbe", "media", () -> commands.attachmentProbe(null)),
        lacking("SubtitleFiles", "probe", () -> new SubtitleFiles(null, documents)),
        lacking("SubtitleFiles", "documents", () -> new SubtitleFiles(probe, null)),
        lacking("SubtitleFiles.run", "tracks", () -> files.run(null, new TrackResults(0))),
        lacking("SubtitleFiles.run", "results", () -> files.run(List.of(), null)),
        lacking("SubtitleGate.decideFile", "streams", () -> SubtitleGate.decideFile(null)),
        lacking(
            "SubtitleGate.gate",
            "request",
            () -> SubtitleGate.gate(null, List.of(), new TrackResults(0))),
        lacking("TrackDocuments", "limits", () -> new TrackDocuments(processes, commands, null)),
        lacking(
            "TrackDocuments.deliverFileTrack",
            "track",
            () -> documents.deliverFileTrack(null, SUBTITLE_FILE)),
        lacking(
            "TrackDocuments.deliverFileTrack",
            "file",
            () -> documents.deliverFileTrack(gated, null)),
        lacking("TrackResults.extraction", "fonts", () -> new TrackResults(0).extraction(null)));
  }

  private static Arguments lacking(String call, String argument, ThrowingCallable calling) {
    return Arguments.of(call + ": " + argument, argument, calling);
  }
}

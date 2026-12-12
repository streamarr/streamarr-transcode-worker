package com.streamarr.transcode.engine;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.audio.AudioEncodeOptions;
import com.streamarr.transcode.engine.command.EncodeFeatureCheck;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.command.architecturefixture.CommandBoundaryFixtures;
import com.streamarr.transcode.engine.fmp4.CopiedFrames;
import com.streamarr.transcode.engine.fmp4.CopiedOpusPackets;
import com.streamarr.transcode.engine.fmp4.EncodeOutputCheck;
import com.streamarr.transcode.engine.fmp4.FragmentedMp4Reader;
import com.streamarr.transcode.engine.fmp4.SegmentAssembler;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("FFmpeg Command Architecture Tests")
class CommandArchitectureTest {

  private static final String COMMAND = "com.streamarr.transcode.engine.command..";

  private static final JavaClasses COMMAND_CLASSES =
      new ClassFileImporter()
          .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
          .importPackages("com.streamarr.transcode.engine.command");

  // The root holds both job values and lifecycle owners. Only the values and their nested
  // variants and builders are inputs to a recipe.
  private static final Set<Class<?>> JOB_VALUES =
      Set.of(
          AssumedSourceMatrix.class,
          AudioDecision.class,
          AudioMode.class,
          AudioRendition.class,
          AudioRenditions.class,
          BitstreamRewrite.class,
          BurnedInSubtitle.class,
          ChromaSubsampling.class,
          CodecFamily.class,
          Deinterlace.class,
          EncodeFeature.class,
          EncoderPreset.class,
          FfmpegPipeline.class,
          HdrTransfer.class,
          MediaTime.class,
          OutputFrameRate.class,
          PictureFormat.class,
          PlannedCopyOutput.class,
          SegmentIntervals.class,
          SourceAudio.class,
          StaticHdrMetadata.class,
          StreamTime.class,
          SubtitleDecision.class,
          SubtitleMode.class,
          TrackFrames.class,
          TranscodeDecision.class,
          TranscodeJob.class,
          TranscodeMode.class,
          TranscodeRequest.class,
          VideoCodecProfile.class,
          VideoCodecTier.class,
          VideoDecision.class,
          VideoDynamicRange.class);

  private static final Set<Class<?>> MEDIA_INPUTS =
      Set.of(
          AudioEncodeOptions.class,
          CopiedFrames.class,
          CopiedOpusPackets.class,
          EncodeOutputCheck.class);

  private static final ArchRule COMMAND_DEPENDENCIES =
      classes()
          .that()
          .resideInAPackage(COMMAND)
          .should()
          .onlyDependOnClassesThat(
              resideInAnyPackage(COMMAND, "java..")
                  .or(
                      describe(
                          "Lombok annotations",
                          type ->
                              type.getName().equals("lombok.Generated")
                                  || type.getName().equals("lombok.NonNull")))
                  .or(describe("engine job values", CommandArchitectureTest::isJobValue))
                  .or(
                      describe(
                          "audio options, copied frame timing and encode output checks",
                          type -> MEDIA_INPUTS.stream().anyMatch(type::isEquivalentTo))));

  private static boolean isJobValue(JavaClass type) {
    return JOB_VALUES.stream()
        .anyMatch(
            value ->
                type.isEquivalentTo(value) || type.getName().startsWith(value.getName() + "$"));
  }

  @Test
  @DisplayName("Should keep FFmpeg recipes independent of execution when building commands")
  void shouldKeepFfmpegRecipesIndependentOfExecutionWhenBuildingCommands() {
    assertThat(COMMAND_CLASSES)
        .extracting(JavaClass::getSimpleName)
        .contains(
            "FfmpegCommandBuilder",
            "HdrEncoderParameters",
            "PlayableSampleEntry",
            "SubtitleOverlay",
            "EncodeFeatureCheck",
            "SubtitleBurnInCheck");
    COMMAND_DEPENDENCIES.check(COMMAND_CLASSES);
  }

  @Test
  @DisplayName("Should use audio options and copied frame timing when building the FFmpeg pipeline")
  void shouldUseAudioOptionsAndCopiedFrameTimingWhenBuildingTheFfmpegPipeline() {
    assertThat(COMMAND_CLASSES.get(FfmpegCommandBuilder.class).getMethodCallsFromSelf())
        .extracting(call -> call.getTargetOwner().getName())
        .contains(
            AudioEncodeOptions.class.getName(),
            CopiedFrames.class.getName(),
            CopiedOpusPackets.class.getName());
  }

  @Test
  @DisplayName("Should use the fragmented MP4 output check when assessing a test encode")
  void shouldUseTheFragmentedMp4OutputCheckWhenAssessingATestEncode() {
    assertThat(COMMAND_CLASSES.get(EncodeFeatureCheck.class).getMethodCallsFromSelf())
        .extracting(call -> call.getTargetOwner().getName())
        .contains(EncodeOutputCheck.class.getName());
  }

  @Test
  @DisplayName("Should accept job and audio inputs when assembling a command")
  void shouldAcceptJobAndAudioInputsWhenAssemblingACommand() {
    COMMAND_DEPENDENCIES.check(
        new ClassFileImporter().importClasses(CommandBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should reject lifecycle owners and segment assembly when building a command")
  void shouldRejectLifecycleOwnersAndSegmentAssemblyWhenBuildingACommand() {
    var commands = new ClassFileImporter().importClasses(CommandBoundaryFixtures.Forbidden.class);
    var targets = new HashSet<String>();
    COMMAND_DEPENDENCIES
        .evaluate(commands)
        .<Dependency>handleViolations(
            (violations, _) ->
                violations.forEach(edge -> targets.add(edge.getTargetClass().getName())));
    assertThat(targets)
        .containsExactlyInAnyOrder(
            FfmpegTranscodeEngine.class.getName(),
            ProcessLauncher.class.getName(),
            Producer.class.getName(),
            SegmentMemoryBudget.class.getName(),
            TranscodeCapabilityService.class.getName(),
            FragmentedMp4Reader.class.getName(),
            SegmentAssembler.class.getName());
  }
}

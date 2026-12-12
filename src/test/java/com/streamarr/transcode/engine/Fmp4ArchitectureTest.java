package com.streamarr.transcode.engine;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.codec.HevcProfileTierLevel;
import com.streamarr.transcode.engine.audio.AudioEncodeOptions;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.architecturefixture.Fmp4BoundaryFixtures;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Fragmented MP4 Architecture Tests")
class Fmp4ArchitectureTest {

  private static final String OUTPUT = "com.streamarr.transcode.engine.fmp4..";

  // The engine supplies job decisions, timing values and a source of packet times. It retains
  // ownership of the processes, packet channel, memory budget, timer and segment delivery.
  private static final Set<Class<?>> OUTPUT_INPUTS =
      Set.of(
          AssumedSourceMatrix.class,
          BitstreamRewrite.class,
          ChromaSubsampling.class,
          HdrTransfer.class,
          HevcProfileTierLevel.class,
          MediaTicks.class,
          MediaTime.class,
          OutputFrameRate.class,
          PictureFormat.class,
          PlannedCopyOutput.class,
          ProductionTiming.class,
          SegmentIntervals.class,
          SourceAudio.class,
          StaticHdrMetadata.class,
          StreamTime.class,
          TimeBase.class,
          TrackFrames.class,
          VideoCodecProfile.class,
          VideoDecision.class,
          VideoDynamicRange.class,
          VideoPacketTiming.class,
          VideoPacketTimings.class);

  private static final ArchRule OUTPUT_DEPENDENCIES =
      classes()
          .that()
          .resideInAPackage(OUTPUT)
          .should()
          .onlyDependOnClassesThat(
              resideInAnyPackage(OUTPUT, "java..")
                  .or(
                      describe(
                          "Lombok annotations",
                          type ->
                              type.getName().equals("lombok.Generated")
                                  || type.getName().equals("lombok.NonNull")))
                  .or(
                      describe(
                          "codec formatting, engine values and packet timing input",
                          Fmp4ArchitectureTest::isOutputInput)));

  private static boolean isOutputInput(JavaClass type) {
    return OUTPUT_INPUTS.stream()
        .anyMatch(
            input ->
                type.isEquivalentTo(input) || type.getName().startsWith(input.getName() + "$"));
  }

  @Test
  @DisplayName(
      "Should stay independent of the job lifecycle when production code processes fragmented MP4")
  void shouldStayIndependentOfTheJobLifecycleWhenProductionCodeProcessesFragmentedMp4() {
    var output =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.streamarr.transcode.engine.fmp4");
    assertThat(output)
        .extracting(JavaClass::getSimpleName)
        .contains(
            "FragmentedMp4Reader",
            "CodecConfigurationReader",
            "EncodeOutputCheck",
            "VideoOutputCheck",
            "InitializationSegmentRewrite",
            "VideoSampleRewrite",
            "CopiedCodec",
            "FragmentedMp4RpuMover",
            "DolbyVisionRpu",
            "SegmentAssembler",
            "ProducedSegment");
    OUTPUT_DEPENDENCIES.check(output);
  }

  @Test
  @DisplayName("Should accept engine decisions and packet times when assembling fragmented MP4")
  void shouldAcceptEngineDecisionsAndPacketTimesWhenAssemblingFragmentedMp4() {
    OUTPUT_DEPENDENCIES.check(
        new ClassFileImporter().importClasses(Fmp4BoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName(
      "Should reject audio, command and lifecycle dependencies when assembling fragmented MP4")
  void shouldRejectAudioCommandAndLifecycleDependenciesWhenAssemblingFragmentedMp4() {
    var output = new ClassFileImporter().importClasses(Fmp4BoundaryFixtures.Forbidden.class);
    var targets = new HashSet<String>();
    OUTPUT_DEPENDENCIES
        .evaluate(output)
        .<Dependency>handleViolations(
            (violations, _) ->
                violations.forEach(edge -> targets.add(edge.getTargetClass().getName())));
    assertThat(targets)
        .containsExactlyInAnyOrder(
            Producer.class.getName(),
            ProcessLauncher.class.getName(),
            SegmentMemoryBudget.class.getName(),
            SegmentSink.class.getName(),
            AudioEncodeOptions.class.getName(),
            FfmpegCommandBuilder.class.getName());
  }
}

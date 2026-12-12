package com.streamarr.transcode.engine;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import com.streamarr.transcode.engine.audio.architecturefixture.AudioBoundaryFixtures;
import com.streamarr.transcode.engine.command.FfmpegCommandBuilder;
import com.streamarr.transcode.engine.fmp4.CopiedFrames;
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
@DisplayName("Audio Routing Architecture Tests")
class AudioArchitectureTest {

  private static final String AUDIO = "com.streamarr.transcode.engine.audio..";

  private static final Set<Class<?>> AUDIO_VALUES =
      Set.of(
          AudioDecision.class,
          SourceAudio.class,
          SourceAudio.LoRoLevels.class,
          Speaker.class,
          SpeakerLayout.class);

  private static final ArchRule AUDIO_DEPENDENCIES =
      classes()
          .that()
          .resideInAPackage(AUDIO)
          .should()
          .onlyDependOnClassesThat(
              resideInAnyPackage(AUDIO, "java..")
                  .or(
                      describe(
                          "Lombok annotations",
                          type ->
                              type.getName().equals("lombok.Generated")
                                  || type.getName().equals("lombok.NonNull")))
                  .or(
                      describe(
                          "the job's audio and speaker values",
                          type -> AUDIO_VALUES.stream().anyMatch(type::isEquivalentTo))));

  @Test
  @DisplayName("Should use only shared audio values when routing channels and selecting filters")
  void shouldUseOnlySharedAudioValuesWhenRoutingChannelsAndSelectingFilters() {
    var audio =
        new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.streamarr.transcode.engine.audio");
    assertThat(audio)
        .extracting(JavaClass::getSimpleName)
        .contains(
            "AudioEncodeOptions",
            "ChannelStage",
            "DownmixMatrix",
            "DownmixFilter",
            "DownmixLimiter",
            "DownmixLimiterPhases");
    AUDIO_DEPENDENCIES.check(audio);
  }

  @Test
  @DisplayName("Should accept a source and decision when choosing the output layout")
  void shouldAcceptASourceAndDecisionWhenChoosingTheOutputLayout() {
    AUDIO_DEPENDENCIES.check(
        new ClassFileImporter().importClasses(AudioBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName(
      "Should reject dependencies on commands, fragmented MP4 and process control when routing audio")
  void shouldRejectDependenciesOnCommandsFragmentedMp4AndProcessControlWhenRoutingAudio() {
    var audio = new ClassFileImporter().importClasses(AudioBoundaryFixtures.Forbidden.class);
    var targets = new HashSet<String>();
    AUDIO_DEPENDENCIES
        .evaluate(audio)
        .<Dependency>handleViolations(
            (violations, _) ->
                violations.forEach(edge -> targets.add(edge.getTargetClass().getName())));
    assertThat(targets)
        .containsExactlyInAnyOrder(
            FfmpegCommandBuilder.class.getName(), CopiedFrames.class.getName(),
            Producer.class.getName(), ProcessLauncher.class.getName());
  }
}

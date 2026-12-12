package com.streamarr.transcode.probe;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.equivalentTo;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.KeyframePacketScanReason;
import com.streamarr.transcode.probe.container.ContainerBoundaryFixtures;
import com.streamarr.transcode.probe.container.ContainerIndex;
import com.streamarr.transcode.probe.container.KeyframeIndex;
import com.streamarr.transcode.probe.container.StreamMeasurement;
import com.streamarr.transcode.probe.container.matroska.MatroskaCueReader;
import com.streamarr.transcode.probe.container.matroska.MatroskaSourceFacts;
import com.streamarr.transcode.probe.container.matroska.MatroskaTrackDuration;
import com.streamarr.transcode.probe.container.matroska.architecturefixture.MatroskaBoundaryFixtures;
import com.streamarr.transcode.probe.container.mp4.Mp4File;
import com.streamarr.transcode.probe.container.mp4.Mp4SyncSampleReader;
import com.streamarr.transcode.probe.container.mp4.architecturefixture.Mp4BoundaryFixtures;
import com.tngtech.archunit.core.domain.Dependency;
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
@DisplayName("Probe Container Architecture Tests")
class ProbeContainerArchitectureTest {

  private static final String COMMON = "com.streamarr.transcode.probe.container";
  private static final String MP4 = COMMON + ".mp4..";
  private static final String MATROSKA = COMMON + ".matroska..";
  private static final JavaClasses CONTAINERS =
      new ClassFileImporter()
          .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
          .importPackages(COMMON);

  private static ArchRule independentReader(String origin) {
    return classes()
        .that(resideInAPackage(origin))
        .should()
        .onlyDependOnClassesThat(
            resideInAnyPackage(origin, COMMON, "java..", "org.slf4j..")
                .or(equivalentTo(lombok.Generated.class))
                .or(equivalentTo(lombok.NonNull.class))
                .or(equivalentTo(KeyframePacketScanReason.class)));
  }

  @Test
  @DisplayName("Should keep shared index values independent when readers consume them")
  void shouldKeepSharedIndexValuesIndependentWhenReadersConsumeThem() {
    var shared = CONTAINERS.that(resideInAPackage(COMMON));
    assertThat(shared.contain(ContainerIndex.class)).isTrue();
    assertThat(shared.contain(KeyframeIndex.class)).isTrue();
    assertThat(shared.contain(StreamMeasurement.class)).isTrue();
    independentReader(COMMON).check(CONTAINERS);
  }

  @Test
  @DisplayName("Should reject readers and execution when shared index values depend on them")
  void shouldRejectReadersAndExecutionWhenSharedIndexValuesDependOnThem() {
    assertThat(rejectedTargets(COMMON, ContainerBoundaryFixtures.Forbidden.class))
        .containsExactlyInAnyOrder(
            FfprobeExecutor.class.getName(), Mp4SyncSampleReader.class.getName());
  }

  @Test
  @DisplayName(
      "Should allow keyframes and a packet scan reason when shared index values contain them")
  void shouldAllowKeyframesAndAPacketScanReasonWhenSharedIndexValuesContainThem() {
    independentReader(COMMON)
        .check(new ClassFileImporter().importClasses(ContainerBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should keep MP4 reading independent when the probe reads a movie")
  void shouldKeepMp4ReadingIndependentWhenTheProbeReadsAMovie() {
    var readers = CONTAINERS.that(resideInAPackage(MP4));
    assertThat(readers.contain(Mp4SyncSampleReader.class)).isTrue();
    assertThat(readers.contain(Mp4File.class)).isTrue();
    independentReader(MP4).check(CONTAINERS);
  }

  @Test
  @DisplayName("Should reject execution when MP4 readers depend on it")
  void shouldRejectExecutionWhenMp4ReadersDependOnIt() {
    assertThat(rejectedTargets(MP4, Mp4BoundaryFixtures.Forbidden.class))
        .containsExactly(FfprobeExecutor.class.getName());
  }

  @Test
  @DisplayName("Should allow the shared index when MP4 readers return it")
  void shouldAllowTheSharedIndexWhenMp4ReadersReturnIt() {
    independentReader(MP4)
        .check(new ClassFileImporter().importClasses(Mp4BoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should reject Matroska cues when MP4 readers depend on them")
  void shouldRejectMatroskaCuesWhenMp4ReadersDependOnThem() {
    assertThat(rejectedTargets(MP4, Mp4BoundaryFixtures.MatroskaDependency.class))
        .containsExactly(MatroskaCueReader.class.getName());
  }

  @Test
  @DisplayName("Should keep Matroska reading independent when the probe reads cues and track facts")
  void shouldKeepMatroskaReadingIndependentWhenTheProbeReadsCuesAndTrackFacts() {
    var readers = CONTAINERS.that(resideInAPackage(MATROSKA));
    assertThat(readers.contain(MatroskaCueReader.class)).isTrue();
    assertThat(readers.contain(MatroskaSourceFacts.class)).isTrue();
    assertThat(readers.contain(MatroskaTrackDuration.class)).isTrue();
    independentReader(MATROSKA).check(CONTAINERS);
  }

  @Test
  @DisplayName("Should reject MP4 and execution when Matroska readers depend on them")
  void shouldRejectMp4AndExecutionWhenMatroskaReadersDependOnThem() {
    assertThat(rejectedTargets(MATROSKA, MatroskaBoundaryFixtures.Forbidden.class))
        .containsExactlyInAnyOrder(
            FfprobeExecutor.class.getName(), Mp4SyncSampleReader.class.getName());
  }

  @Test
  @DisplayName("Should allow the shared index when Matroska readers return it")
  void shouldAllowTheSharedIndexWhenMatroskaReadersReturnIt() {
    independentReader(MATROSKA)
        .check(new ClassFileImporter().importClasses(MatroskaBoundaryFixtures.Allowed.class));
  }

  private static Set<String> rejectedTargets(String origin, Class<?> fixture) {
    var targets = new HashSet<String>();
    independentReader(origin)
        .evaluate(new ClassFileImporter().importClasses(fixture))
        .<Dependency>handleViolations(
            (dependencies, _) ->
                dependencies.forEach(
                    dependency -> targets.add(dependency.getTargetClass().getName())));
    return targets;
  }
}

package com.streamarr.transcode;

import static com.tngtech.archunit.base.DescribedPredicate.describe;
import static com.tngtech.archunit.core.domain.Dependency.Predicates.dependency;
import static com.tngtech.archunit.core.domain.Dependency.Predicates.dependencyTarget;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackages;
import static com.tngtech.archunit.lang.conditions.ArchConditions.onlyHaveDependenciesWhere;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static org.assertj.core.api.Assertions.assertThat;

import build.buf.gen.streamarr.transcode.v1.ProbeAttemptReport;
import com.streamarr.transcode.codec.HevcProfileTierLevel;
import com.streamarr.transcode.codec.architecturefixture.CodecBoundaryFixtures;
import com.streamarr.transcode.engine.TranscodeRequest;
import com.streamarr.transcode.engine.architecturefixture.EngineBoundaryFixtures;
import com.streamarr.transcode.probe.FfprobeExecutor;
import com.streamarr.transcode.probe.architecturefixture.ProbeBoundaryFixtures;
import com.streamarr.transcode.protocol.ProtoUuid;
import com.streamarr.transcode.protocol.WorkerIdentityMetadata;
import com.streamarr.transcode.worker.WorkerRuntime;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.Dependency;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaMethodCall;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import io.grpc.Channel;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

@Tag("UnitTest")
@DisplayName("Architecture Tests")
class ArchitectureTest {

  private static final String CODEC = "com.streamarr.transcode.codec..";
  private static final String ENGINE = "com.streamarr.transcode.engine..";
  private static final String PROBE = "com.streamarr.transcode.probe..";
  private static final String PROTOCOL = "com.streamarr.transcode.protocol..";
  private static final String WORKER = "com.streamarr.transcode.worker..";

  private static final JavaClasses WORKER_CLASSES =
      new ClassFileImporter()
          .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
          .importPackages("com.streamarr.transcode");

  private static final ArchRule CODEC_INDEPENDENCE =
      classes()
          .that(resideInAPackage(CODEC))
          .should()
          .onlyDependOnClassesThat()
          .resideInAnyPackage(CODEC, "java..");

  private static final ArchRule ENGINE_INDEPENDENCE =
      noClasses()
          .that(resideInAPackage(ENGINE))
          .should()
          .dependOnClassesThat()
          .resideInAnyPackage(
              WORKER,
              PROBE,
              PROTOCOL,
              "org.springframework..",
              "io.grpc..",
              "build.buf.gen.streamarr.transcode..");

  // The probe still decodes the attempt ID itself until setup supplies it as a UUID.
  private static final DescribedPredicate<Dependency> PROBE_ATTEMPT_ID_CONVERSION =
      dependency(FfprobeExecutor.class, ProtoUuid.class)
          .and(
              describe(
                  "calls fromProto",
                  edge ->
                      edge.convertTo(JavaMethodCall.class).stream()
                          .anyMatch(call -> call.getName().equals("fromProto"))));

  private static final ArchRule PROBE_INDEPENDENCE =
      classes()
          .that(resideInAPackage(PROBE))
          .should(
              onlyHaveDependenciesWhere(
                      dependencyTarget(
                          resideOutsideOfPackages(
                              WORKER, ENGINE, PROTOCOL, "org.springframework..", "io.grpc..")))
                  .ignoreDependency(PROBE_ATTEMPT_ID_CONVERSION));

  @Test
  @DisplayName("Should keep codec formatting independent when the engine and probe share it")
  void shouldKeepCodecFormattingIndependentWhenTheEngineAndProbeShareIt() {
    var codec = WORKER_CLASSES.that(resideInAPackage(CODEC));
    assertThat(codec.contain(HevcProfileTierLevel.class)).isTrue();
    CODEC_INDEPENDENCE.check(WORKER_CLASSES);
  }

  @Test
  @DisplayName("Should call the same formatter when the engine and probe name HEVC streams")
  void shouldCallTheSameFormatterWhenTheEngineAndProbeNameHevcStreams() {
    var formatter =
        WORKER_CLASSES
            .get(HevcProfileTierLevel.class)
            .getMethod("codecString", String.class, byte[].class);

    assertThat(formatter.getCallsOfSelf())
        .extracting(JavaMethodCall::getOriginOwner)
        .anyMatch(resideInAPackage(ENGINE))
        .anyMatch(resideInAPackage(PROBE));
  }

  @Test
  @DisplayName("Should reject worker and SDK types when codec formatting depends on them")
  void shouldRejectWorkerAndSdkTypesWhenCodecFormattingDependsOnThem() {
    assertThat(rejectedTargets(CODEC_INDEPENDENCE, CodecBoundaryFixtures.Forbidden.class))
        .containsExactlyInAnyOrder(
            TranscodeRequest.class.getName(),
            FfprobeExecutor.class.getName(),
            WorkerRuntime.class.getName(),
            ProtoUuid.class.getName(),
            ProbeAttemptReport.class.getName());
  }

  @Test
  @DisplayName("Should allow codec formatting when it depends on plain Java values")
  void shouldAllowCodecFormattingWhenItDependsOnPlainJavaValues() {
    CODEC_INDEPENDENCE.check(
        new ClassFileImporter().importClasses(CodecBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should keep the engine independent when other worker packages change")
  void shouldKeepTheEngineIndependentWhenOtherWorkerPackagesChange() {
    assertThat(WORKER_CLASSES.that(resideInAPackage(ENGINE)))
        .extracting(JavaClass::getName)
        .contains(TranscodeRequest.class.getName());
    ENGINE_INDEPENDENCE.check(WORKER_CLASSES);
  }

  @Test
  @DisplayName("Should keep the probe independent when other worker packages change")
  void shouldKeepTheProbeIndependentWhenOtherWorkerPackagesChange() {
    assertThat(WORKER_CLASSES.that(resideInAPackage(PROBE)))
        .extracting(JavaClass::getName)
        .contains(FfprobeExecutor.class.getName());
    PROBE_INDEPENDENCE.check(WORKER_CLASSES);
  }

  @Test
  @DisplayName("Should reject each forbidden dependency when the engine crosses its boundary")
  void shouldRejectEachForbiddenDependencyWhenTheEngineCrossesItsBoundary() {
    assertThat(rejectedTargets(ENGINE_INDEPENDENCE, EngineBoundaryFixtures.Forbidden.class))
        .containsExactlyInAnyOrder(
            WorkerRuntime.class.getName(),
            FfprobeExecutor.class.getName(),
            ProtoUuid.class.getName(),
            ApplicationContext.class.getName(),
            Channel.class.getName(),
            ProbeAttemptReport.class.getName());
  }

  @Test
  @DisplayName("Should reject each forbidden dependency when the probe crosses its boundary")
  void shouldRejectEachForbiddenDependencyWhenTheProbeCrossesItsBoundary() {
    assertThat(rejectedTargets(PROBE_INDEPENDENCE, ProbeBoundaryFixtures.Forbidden.class))
        .containsExactlyInAnyOrder(
            WorkerRuntime.class.getName(),
            TranscodeRequest.class.getName(),
            ProtoUuid.class.getName(),
            WorkerIdentityMetadata.class.getName(),
            ApplicationContext.class.getName(),
            Channel.class.getName());
  }

  @Test
  @DisplayName("Should allow an engine dependency when it uses the engine's own request")
  void shouldAllowAnEngineDependencyWhenItUsesTheEnginesOwnRequest() {
    ENGINE_INDEPENDENCE.check(
        new ClassFileImporter().importClasses(EngineBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should allow a probe dependency when it uses a generated probe report")
  void shouldAllowAProbeDependencyWhenItUsesAGeneratedProbeReport() {
    PROBE_INDEPENDENCE.check(
        new ClassFileImporter().importClasses(ProbeBoundaryFixtures.Allowed.class));
  }

  @Test
  @DisplayName("Should keep Spring out of every class when it is not one of the Boot classes")
  void shouldKeepSpringOutOfEveryClassWhenItIsNotOneOfTheBootClasses() {
    noClasses()
        .that()
        .doNotHaveSimpleName("TranscodeWorkerApplication")
        .and()
        .doNotHaveSimpleName("WorkerActuatorConfiguration")
        .and()
        .doNotHaveSimpleName("SessionAcceptanceTimeoutFailureAnalyzer")
        .should()
        .dependOnClassesThat()
        .resideInAPackage("org.springframework..")
        .check(WORKER_CLASSES);
  }

  private static Set<String> rejectedTargets(ArchRule rule, Class<?> fixture) {
    var classes = new ClassFileImporter().importClasses(fixture);
    var targets = new HashSet<String>();
    rule.evaluate(classes)
        .<Dependency>handleViolations(
            (dependencies, _) ->
                dependencies.forEach(
                    dependency -> targets.add(dependency.getTargetClass().getName())));
    return targets;
  }
}

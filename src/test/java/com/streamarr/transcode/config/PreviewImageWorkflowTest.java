package com.streamarr.transcode.config;

import static com.streamarr.transcode.config.WorkflowDefinition.actionSteps;
import static com.streamarr.transcode.config.WorkflowDefinition.inputs;
import static com.streamarr.transcode.config.WorkflowDefinition.job;
import static com.streamarr.transcode.config.WorkflowDefinition.map;
import static com.streamarr.transcode.config.WorkflowDefinition.steps;
import static com.streamarr.transcode.config.WorkflowDefinition.workflow;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

@Tag("UnitTest")
@Timeout(value = 2, unit = TimeUnit.MINUTES, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
@DisplayName("Preview Image Workflow Tests")
class PreviewImageWorkflowTest {

  private static final String PREVIEW = "preview.yml";
  private static final String CLEANUP = "preview-cleanup.yml";
  private static final String AUTHORIZE_JOB = "authorize_preview";
  private static final String BUILD_JOB = "build_preview";
  private static final String PUBLISH_JOB = "publish_preview";
  private static final String CLEANUP_JOB = "delete_preview_tag";
  private static final Map<String, String> DOCKER_HUB_SECRETS =
      Map.of(
          "dockerhub-username", "${{ secrets.DOCKERHUB_USERNAME }}",
          "dockerhub-token", "${{ secrets.DOCKERHUB_TOKEN }}");

  @Test
  @DisplayName("Should ask for shared authorization when a trusted comment requests a preview")
  void shouldAskForSharedAuthorizationWhenATrustedCommentRequestsAPreview() throws IOException {
    var workflow = workflow(PREVIEW);
    var authorize = job(PREVIEW, AUTHORIZE_JOB);

    // YAML 1.1 reads the unquoted key "on" as true.
    assertThat(workflow)
        .containsEntry(true, Map.of("issue_comment", Map.of("types", List.of("created"))))
        .containsEntry("permissions", Map.of());
    assertThat(authorize)
        .containsOnlyKeys("if", "permissions", "uses")
        .containsEntry("permissions", Map.of("pull-requests", "read"));
    assertThat(authorize.get("if").toString())
        .isEqualToNormalizingWhitespace(
            """
            github.event.issue.pull_request
            && github.event.comment.body == '/deploy-preview'
            && contains(fromJSON('["OWNER","MEMBER","COLLABORATOR"]'), github.event.comment.author_association)
            """);
  }

  @Test
  @DisplayName("Should hold no secret or write access when building pull request code")
  void shouldHoldNoSecretOrWriteAccessWhenBuildingPullRequestCode() throws IOException {
    var build = job(PREVIEW, BUILD_JOB);

    assertThat(String.valueOf(workflow(PREVIEW).get("env"))).doesNotContainIgnoringCase("secrets");
    assertThat(build.keySet())
        .isSubsetOf("needs", "runs-on", "timeout-minutes", "permissions", "env", "steps");
    assertThat(build)
        .containsEntry("needs", AUTHORIZE_JOB)
        .containsEntry("permissions", Map.of("contents", "read"));
    assertThat(build.toString()).doesNotContainIgnoringCase("secrets", "token");
    assertThat(steps(build))
        .filteredOn(step -> usesOf(step).startsWith("actions/checkout@"))
        .singleElement()
        .extracting(step -> inputs(step).get("persist-credentials"))
        .isEqualTo(false);
  }

  @Test
  @DisplayName("Should stop the build after thirty minutes when a preview hangs")
  void shouldStopTheBuildAfterThirtyMinutesWhenAPreviewHangs() throws IOException {
    assertThat(job(PREVIEW, BUILD_JOB)).containsEntry("timeout-minutes", 30);
  }

  @Test
  @DisplayName("Should load only pinned or bundled actions when building pull request code")
  void shouldLoadOnlyPinnedOrBundledActionsWhenBuildingPullRequestCode() throws IOException {
    assertThat(buildActions())
        .isNotEmpty()
        .extracting(PreviewImageWorkflowTest::usesOf)
        .allMatch(action ->
            action.startsWith("$/") || action.matches("[\\w.-]+(/[\\w.-]+)+@[0-9a-f]{40}"));
  }

  @Test
  @DisplayName("Should use no Actions cache when building pull request code")
  void shouldUseNoActionsCacheWhenBuildingPullRequestCode() throws IOException {
    var actions = buildActions();

    assertThat(actions)
        .extracting(PreviewImageWorkflowTest::usesOf)
        .noneMatch(action -> action.contains("cache") || action.contains("setup-maven"));
    assertThat(actions)
        .flatExtracting(step -> inputs(step).keySet())
        .noneMatch(input -> input.startsWith("cache"));
    // setup-node restores a package manager's cache unless this input turns that off.
    assertThat(actions)
        .filteredOn(step -> usesOf(step).startsWith("actions/setup-node@"))
        .isNotEmpty()
        .extracting(step -> inputs(step).get("package-manager-cache"))
        .containsOnly(false);
  }

  @ParameterizedTest(name = "run {0}, attempt {1}")
  @CsvSource({"123, 2", "9876543210, 1"})
  @DisplayName(
      "Should upload this attempt's image of the authorized commit when the build succeeds")
  void shouldUploadThisAttemptsImageOfTheAuthorizedCommitWhenTheBuildSucceeds(
      String runId, String runAttempt, @TempDir Path directory) throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result =
        preview.build(preview.authorizedHead().runId(runId).runAttempt(runAttempt).build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    var archive = preview.uploadedArchive("preview-image", "preview-image.tar");
    var expectedImage =
        "index.docker.io/streamarr/streamarr-transcode-worker:build-%s-%s-x86_64"
            .formatted(runId, runAttempt);
    assertThat(archive.keySet()).isEqualTo(Set.of(expectedImage));
    var image = map(archive.get(expectedImage));
    assertThat(image).containsEntry("platform", "linux/amd64");
    assertThat(map(image.get("labels")))
        .containsEntry("org.opencontainers.image.revision", preview.head())
        .containsEntry("org.opencontainers.image.version", preview.head());
  }

  @Test
  @DisplayName("Should build the authorized commit when the branch advances before the checkout")
  void shouldBuildTheAuthorizedCommitWhenTheBranchAdvancesBeforeTheCheckout(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);
    var scenario = preview.authorizedHead().build();
    preview.advanceBranch();

    var result = preview.build(scenario);

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(preview.builtImages().values())
        .singleElement()
        .extracting(labels -> map(labels).get("org.opencontainers.image.revision"))
        .isEqualTo(scenario.authorizedRevision());
  }

  @Test
  @DisplayName("Should build the checkout with its FFmpeg buildpack when building a preview")
  void shouldBuildTheCheckoutWithItsFfmpegBuildpackWhenBuildingAPreview(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    var checkout = preview.buildDirectory();
    assertThat(preview.packInputs())
        .containsOnly(
            Map.of(
                "source",
                checkout,
                "buildpacks",
                List.of("paketo-buildpacks/java", checkout + "/buildpacks/ffmpeg")));
  }

  @Test
  @DisplayName("Should run Maven on Zulu Java 25 when building a preview")
  void shouldRunMavenOnZuluJava25WhenBuildingAPreview(@TempDir Path directory) throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().build());

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(preview.mavenJavaHomes()).containsOnly("zulu-25");
  }

  @ParameterizedTest(name = "authorized revision {0}")
  @ValueSource(
      strings = {
        "",
        "main",
        "refs/pull/42/head",
        "aaaaaaa",
        "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"
      })
  @DisplayName("Should check nothing out when authorization supplies no full commit")
  void shouldCheckNothingOutWhenAuthorizationSuppliesNoFullCommit(
      String revision, @TempDir Path directory) throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().authorizedRevision(revision).build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.workspace()).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should build nothing when the checkout is not the authorized commit")
  void shouldBuildNothingWhenTheCheckoutIsNotTheAuthorizedCommit(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result =
        preview.build(
            preview.authorizedHead().checkedOutRevision(preview.defaultBranchHead()).build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.builtImages()).isEmpty();
    assertThat(preview.uploads()).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should upload nothing when the build labels the image with another commit")
  void shouldUploadNothingWhenTheBuildLabelsTheImageWithAnotherCommit(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);
    preview.commitDuringPreparation();

    var result = preview.build(preview.authorizedHead().build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.builtImages()).as("an image to refuse").isNotEmpty();
    assertThat(preview.uploads()).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should upload nothing when a line feed follows the commit in the revision label")
  void shouldUploadNothingWhenALineFeedFollowsTheCommitInTheRevisionLabel(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().revisionLabelSuffix("\n").build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.builtImages()).as("an image to refuse").isNotEmpty();
    assertThat(preview.uploads()).isEmptyDirectory();
  }

  @ParameterizedTest
  @ValueSource(strings = {"linux/arm64", "windows/amd64"})
  @DisplayName("Should upload nothing when the image is not for linux/amd64")
  void shouldUploadNothingWhenTheImageIsNotForLinuxAmd64(String platform, @TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().imagePlatform(platform).build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.builtImages()).as("an image to refuse").isNotEmpty();
    assertThat(preview.uploads()).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should upload nothing when the image fails its media checks")
  void shouldUploadNothingWhenTheImageFailsItsMediaChecks(@TempDir Path directory)
      throws Exception {
    var preview = new PreviewBuildFixture(directory);

    var result = preview.build(preview.authorizedHead().mediaChecksFail(true).build());

    assertThat(result.exitCode()).isNotZero();
    assertThat(preview.builtImages()).as("an image to refuse").isNotEmpty();
    assertThat(preview.uploads()).isEmptyDirectory();
  }

  @Test
  @DisplayName("Should publish with only pull request write access when the build succeeds")
  void shouldPublishWithOnlyPullRequestWriteAccessWhenTheBuildSucceeds() throws IOException {
    assertThat(map(workflow(PREVIEW).get("jobs")))
        .containsOnlyKeys(AUTHORIZE_JOB, BUILD_JOB, PUBLISH_JOB);
    assertThat(job(PREVIEW, PUBLISH_JOB))
        .containsOnlyKeys("needs", "permissions", "uses", "secrets")
        .containsEntry("needs", BUILD_JOB)
        .containsEntry("permissions", Map.of("pull-requests", "write"))
        .containsEntry("secrets", DOCKER_HUB_SECRETS);
  }

  @Test
  @DisplayName(
      "Should clean up without GitHub access when a pull request of this repository closes")
  void shouldCleanUpWithoutGithubAccessWhenAPullRequestOfThisRepositoryCloses() throws IOException {
    var workflow = workflow(CLEANUP);

    assertThat(workflow)
        .containsEntry(true, Map.of("pull_request", Map.of("types", List.of("closed"))))
        .containsEntry("permissions", Map.of());
    assertThat(map(workflow.get("jobs"))).containsOnlyKeys(CLEANUP_JOB);
    assertThat(job(CLEANUP, CLEANUP_JOB))
        .containsOnlyKeys("if", "uses", "secrets")
        .containsEntry("if", "github.event.pull_request.head.repo.full_name == github.repository")
        .containsEntry("secrets", DOCKER_HUB_SECRETS);
  }

  @ParameterizedTest
  @ValueSource(strings = {PREVIEW, CLEANUP})
  @DisplayName("Should leave queueing to the shared workflows when publication and cleanup overlap")
  void shouldLeaveQueueingToTheSharedWorkflowsWhenPublicationAndCleanupOverlap(String fileName)
      throws IOException {
    var workflow = workflow(fileName);

    // The shared jobs queue in one group for each pull request. A caller that held that group would
    // block the shared job that it waits for.
    assertThat(workflow).doesNotContainKey("concurrency");
    assertThat(map(workflow.get("jobs")).values())
        .extracting(WorkflowDefinition::map)
        .noneMatch(job -> job.containsKey("concurrency"));
  }

  private static List<Map<String, Object>> buildActions() throws IOException {
    return actionsOf(steps(job(PREVIEW, BUILD_JOB))).toList();
  }

  private static Stream<Map<String, Object>> actionsOf(List<Map<String, Object>> steps)
      throws IOException {
    var actions = Stream.<Map<String, Object>>empty();
    for (var step : steps) {
      if (!step.containsKey("uses")) {
        continue;
      }

      actions = Stream.concat(actions, Stream.of(step));
      if (usesOf(step).matches("[$.]/.*")) {
        actions =
            Stream.concat(actions, actionsOf(actionSteps(Path.of(usesOf(step).substring(2)))));
      }
    }

    return actions;
  }

  private static String usesOf(Map<String, Object> step) {
    return String.valueOf(step.get("uses"));
  }
}

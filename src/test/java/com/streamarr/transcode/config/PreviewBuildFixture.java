package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.Builder;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs the steps of the preview build job against a pull request's repository. Docker, Pack, Maven
 * and sudo are stand-ins, so a run changes no Docker daemon.
 */
class PreviewBuildFixture {

  private static final Path ACTIONS = Path.of(".github/actions");
  private static final Path BUILDPACK = Path.of("buildpacks/ffmpeg");
  private static final Path BUILD_TOOLS =
      ACTIONS.resolve("pack-build/test-fixtures/image-build.mjs");
  private static final Pattern EXPRESSION = Pattern.compile("\\$\\{\\{ ([^}]+) }}");

  /**
   * A run takes every step and stops at the first failure, so a step cannot use {@code if} or
   * {@code continue-on-error}.
   */
  private static final Set<String> SUPPORTED_STEP_KEYS =
      Set.of("name", "uses", "with", "run", "env", "shell");

  private static final ScriptCommand.Result SUCCESS = new ScriptCommand.Result(0, "");

  private final Path repository;
  private final Path pullRequest;
  private final Path workflowRevision;
  private final Path workspace;
  private final Path runnerTemp;
  private final Path artifacts;
  private final Path standIns;
  private final Path buildTools;
  private final Path state;

  PreviewBuildFixture(Path directory) throws Exception {
    repository = Files.createDirectory(directory.resolve("repository"));
    pullRequest = directory.resolve("pull-request");
    workflowRevision = Files.createDirectory(directory.resolve("workflow-revision"));
    workspace = Files.createDirectory(directory.resolve("workspace"));
    runnerTemp = Files.createDirectory(directory.resolve("runner-temp"));
    artifacts = Files.createDirectory(directory.resolve("artifacts"));
    standIns = Files.createDirectory(directory.resolve("stand-ins"));
    state = directory.resolve("build-state.json");
    buildTools =
        Files.copy(
            BUILD_TOOLS, standIns.resolve("build-tools.mjs"), StandardCopyOption.COPY_ATTRIBUTES);
    for (var tool : List.of("docker", "sudo")) {
      Files.createSymbolicLink(standIns.resolve(tool), buildTools);
    }

    // Hides any Pack on the host until the job installs one.
    ScriptCommand.writeFake(standIns, "pack", "echo 'pack: command not found' && exit 127\n");
    copyTree(ACTIONS, workflowRevision.resolve(ACTIONS));
    createPullRequest();
  }

  private void createPullRequest() throws Exception {
    copyTree(BUILDPACK, repository.resolve(BUILDPACK));
    Files.createSymbolicLink(repository.resolve("mvnw"), buildTools);
    git(repository, "init", "--quiet", "--initial-branch=main");
    commit(repository);
    git(repository, "worktree", "add", "--quiet", "-b", "pull-request", pullRequest.toString());
    replaceActionsWithFailingCopies();
    commit(pullRequest);
  }

  private void replaceActionsWithFailingCopies() throws IOException {
    var failingAction =
        """
        runs:
          using: composite
          steps:
            - shell: bash
              run: echo 'The build ran an action of the pull request' && exit 97
        """;
    for (var action : List.of("pack-build", "prepare-ffmpeg")) {
      var directory = Files.createDirectories(pullRequest.resolve(ACTIONS).resolve(action));
      Files.writeString(directory.resolve("action.yml"), failingAction);
    }

    for (var script : List.of("build-worker-image.sh", "use-classic-image-store.sh")) {
      ScriptCommand.writeFake(
          pullRequest.resolve(ACTIONS).resolve("pack-build"),
          script,
          "echo 'The build ran a script of the pull request' && exit 97\n");
    }
  }

  String head() throws Exception {
    return git(pullRequest, "rev-parse", "HEAD");
  }

  String defaultBranchHead() throws Exception {
    return git(repository, "rev-parse", "HEAD");
  }

  /** Pushes another commit to the pull request's branch. */
  void advanceBranch() throws Exception {
    Files.writeString(pullRequest.resolve("later-change.txt"), "later");
    commit(pullRequest);
  }

  /** Makes the pull request's preparation script add a commit to the checkout before Pack runs. */
  void commitDuringPreparation() throws Exception {
    ScriptCommand.writeFake(
        pullRequest.resolve(BUILDPACK).resolve("bin"),
        "prepare",
        """
        git -c user.name=Preview -c user.email=preview@example.test -c commit.gpgsign=false \\
          commit --quiet --allow-empty --message='A commit that nobody authorized'
        """);
    commit(pullRequest);
  }

  Scenario.ScenarioBuilder authorizedHead() throws Exception {
    return Scenario.builder()
        .authorizedRevision(head())
        .runId("123")
        .runAttempt("2")
        .revisionLabelSuffix("");
  }

  ScriptCommand.Result build(Scenario scenario) throws Exception {
    var job = WorkflowDefinition.job("preview.yml", "build_preview");
    var runnerPlatform = platformOf(job.get("runs-on").toString());
    Files.writeString(
        state,
        new ObjectMapper()
            .writeValueAsString(
                Map.of(
                    "images",
                    Map.of(),
                    "imageStore",
                    "containerd",
                    "platform",
                    Optional.ofNullable(scenario.imagePlatform()).orElse(runnerPlatform),
                    "revisionLabelSuffix",
                    scenario.revisionLabelSuffix(),
                    "runtimeFailure",
                    scenario.mediaChecksFail(),
                    "version",
                    "0.1.0-SNAPSHOT",
                    "contract",
                    "1.84.0.2")));
    var context = new HashMap<String, String>();
    context.put("needs.authorize_preview.outputs.revision", scenario.authorizedRevision());
    context.put("github.repository", "streamarr/streamarr-transcode-worker");
    context.put("github.run_id", scenario.runId());
    context.put("github.run_attempt", scenario.runAttempt());
    context.put("github.workspace", workspace.toString());
    context.put("runner.temp", runnerTemp.toString());
    var environment = resolve(WorkflowDefinition.map(job.get("env")), context);
    environment.forEach((name, value) -> context.put("env." + name, value));
    return new Runner(scenario, context, environment).run(WorkflowDefinition.steps(job));
  }

  private static String platformOf(String hostedRunner) {
    assertThat(hostedRunner).as("the GitHub-hosted runner").matches("ubuntu-\\d+\\.\\d+(-arm)?");
    return hostedRunner.endsWith("-arm") ? "linux/arm64" : "linux/amd64";
  }

  Map<?, ?> builtImages() {
    return (Map<?, ?>) buildState().get("images");
  }

  /** Returns the source directory and buildpacks that Pack used for each image. */
  List<Object> packInputs() {
    return List.copyOf(((Map<?, ?>) buildState().get("inputs")).values());
  }

  /** Returns the {@code JAVA_HOME} of each Maven run. */
  List<Object> mavenJavaHomes() {
    return List.copyOf((List<?>) buildState().get("mavenJavaHomes"));
  }

  private Map<?, ?> buildState() {
    return new ObjectMapper().readValue(state.toFile(), Map.class);
  }

  Path uploads() {
    return artifacts;
  }

  Map<?, ?> uploadedArchive(String artifact, String fileName) {
    var archive = artifacts.resolve(artifact).resolve(fileName);
    assertThat(archive).isRegularFile();
    return new ObjectMapper().readValue(archive.toFile(), Map.class);
  }

  String buildDirectory() throws IOException {
    return workspace.toRealPath().toString();
  }

  Path workspace() {
    return workspace;
  }

  private static void commit(Path checkout) throws Exception {
    git(checkout, "add", "--all");
    git(
        checkout,
        "-c",
        "user.name=Preview fixture",
        "-c",
        "user.email=fixture@example.test",
        "-c",
        "commit.gpgsign=false",
        "commit",
        "--quiet",
        "--message=fixture");
  }

  private static String git(Path repository, String... arguments) throws Exception {
    var command = ScriptCommand.of(Path.of("git")).workingDirectory(repository);
    isolateGit(command);
    for (var argument : arguments) {
      command.argument(argument);
    }

    var result = command.execute();
    assertThat(result.exitCode()).as(result.output()).isZero();
    return result.output().strip();
  }

  private static void isolateGit(ScriptCommand command) {
    command.environment("GIT_CONFIG_GLOBAL", "/dev/null").environment("GIT_CONFIG_NOSYSTEM", "1");
  }

  private static void copyTree(Path source, Path target) throws IOException {
    try (var files = Files.walk(source)) {
      for (var file : files.filter(Files::isRegularFile).toList()) {
        var relative = source.relativize(file);
        if (relative.startsWith("generated")) {
          continue;
        }

        var copy = target.resolve(relative);
        Files.createDirectories(copy.getParent());
        Files.copy(file, copy, StandardCopyOption.COPY_ATTRIBUTES);
      }
    }
  }

  private static Map<String, String> resolve(
      Map<String, Object> values, Map<String, String> context) {
    var resolved = new HashMap<String, String>();
    values.forEach((name, value) ->
        resolved.put(
            name,
            EXPRESSION
                .matcher(value.toString())
                .replaceAll(match -> {
                  assertThat(context).as("the expression's context").containsKey(match.group(1));
                  return Matcher.quoteReplacement(context.get(match.group(1)));
                })));
    return resolved;
  }

  /**
   * The checkout holds {@code checkedOutRevision} when set, or else the workflow's ref. The image
   * is for {@code imagePlatform} when set, or else for the runner's platform.
   */
  @Builder
  record Scenario(
      String authorizedRevision,
      String checkedOutRevision,
      String runId,
      String runAttempt,
      String imagePlatform,
      String revisionLabelSuffix,
      boolean mediaChecksFail) {}

  private final class Runner {

    private final Scenario scenario;
    private final Map<String, String> context;
    private final Map<String, String> environment;

    private Runner(
        Scenario scenario, Map<String, String> context, Map<String, String> environment) {
      this.scenario = scenario;
      this.context = context;
      this.environment = environment;
    }

    private ScriptCommand.Result run(List<Map<String, Object>> steps) throws Exception {
      for (var step : steps) {
        assertThat(SUPPORTED_STEP_KEYS)
            .as("the step keys that this fixture runs")
            .containsAll(step.keySet());
        var result = step.containsKey("run") ? runScript(step) : runAction(step);
        if (result.exitCode() != 0) {
          return result;
        }
      }

      return SUCCESS;
    }

    private ScriptCommand.Result runScript(Map<String, Object> step) throws Exception {
      var command =
          ScriptCommand.of(Path.of("bash"))
              .argument("-e")
              .argument("-c")
              .argument(step.get("run").toString())
              .workingDirectory(workspace)
              .prependPath(standIns)
              .environment("HOME", runnerTemp.toString())
              .environment("RUNNER_TEMP", runnerTemp.toString())
              .environment("FAKE_BUILD_STATE", state.toString());
      isolateGit(command);
      environment.forEach(command::environment);
      resolve(WorkflowDefinition.map(step.get("env")), context).forEach(command::environment);
      return command.execute();
    }

    private ScriptCommand.Result runAction(Map<String, Object> step) throws Exception {
      var action = step.get("uses").toString();
      var inputs = resolve(WorkflowDefinition.inputs(step), context);
      if (action.startsWith("$/")) {
        return runComposite(workflowRevision.resolve(action.substring(2)), inputs);
      }

      if (action.startsWith("./")) {
        return runComposite(workspace.resolve(action), inputs);
      }

      return switch (action.substring(0, action.indexOf('@'))) {
        case "actions/checkout" -> checkOut(inputs.getOrDefault("ref", ""));
        case "actions/upload-artifact" -> upload(inputs);
        case "actions/setup-java" -> setUpJava(inputs);
        case "actions/setup-node" -> SUCCESS;
        case "buildpacks/github-actions/setup-pack" -> installPack();
        default -> throw new AssertionError("The build job runs an unexpected action: " + action);
      };
    }

    private ScriptCommand.Result runComposite(Path directory, Map<String, String> inputs)
        throws Exception {
      var actionContext = new HashMap<>(context);
      actionContext.put("github.action_path", directory.toString());
      inputs.forEach((name, value) -> actionContext.put("inputs." + name, value));
      return new Runner(scenario, actionContext, environment)
          .run(WorkflowDefinition.actionSteps(directory));
    }

    private ScriptCommand.Result checkOut(String ref) throws Exception {
      // The action checks out the default branch when the ref is empty, and fetches one commit.
      var requested = ref.isEmpty() ? "HEAD" : ref;
      var revision = Optional.ofNullable(scenario.checkedOutRevision()).orElse(requested);
      git(workspace, "init", "--quiet");
      git(workspace, "fetch", "--quiet", "--depth=1", repository.toUri().toString(), revision);
      git(workspace, "checkout", "--quiet", "--detach", "FETCH_HEAD");
      return SUCCESS;
    }

    private ScriptCommand.Result setUpJava(Map<String, String> inputs) {
      environment.put("JAVA_HOME", inputs.get("distribution") + "-" + inputs.get("java-version"));
      return SUCCESS;
    }

    private ScriptCommand.Result installPack() throws IOException {
      var pack = standIns.resolve("pack");
      Files.delete(pack);
      Files.createSymbolicLink(pack, buildTools);
      return SUCCESS;
    }

    private ScriptCommand.Result upload(Map<String, String> inputs) throws IOException {
      var file = Path.of(inputs.get("path"));
      assertThat(file).as("the uploaded file").isRegularFile();
      // The action names an artifact after its file, not its name input, when it uploads the file
      // without an archive.
      var archived = !"false".equals(inputs.get("archive"));
      var name = archived ? inputs.get("name") : file.getFileName().toString();
      var artifact = Files.createDirectory(artifacts.resolve(name));
      Files.copy(file, artifact.resolve(file.getFileName()));
      return SUCCESS;
    }
  }
}

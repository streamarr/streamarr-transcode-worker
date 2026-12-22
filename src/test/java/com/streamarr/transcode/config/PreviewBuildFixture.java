package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
  private static final ScriptCommand.Result SUCCESS = new ScriptCommand.Result(0, "");

  private final Path pullRequest;
  private final Path workflowRevision;
  private final Path workspace;
  private final Path runnerTemp;
  private final Path artifacts;
  private final Path standIns;
  private final Path buildTools;
  private final Path state;

  PreviewBuildFixture(Path directory) throws Exception {
    pullRequest = Files.createDirectory(directory.resolve("pull-request"));
    workflowRevision = Files.createDirectory(directory.resolve("workflow-revision"));
    workspace = Files.createDirectory(directory.resolve("workspace"));
    runnerTemp = Files.createDirectory(directory.resolve("runner-temp"));
    artifacts = Files.createDirectory(directory.resolve("artifacts"));
    standIns = Files.createDirectory(directory.resolve("stand-ins"));
    state = directory.resolve("build-state.json");
    buildTools =
        Files.copy(
            BUILD_TOOLS, standIns.resolve("build-tools.mjs"), StandardCopyOption.COPY_ATTRIBUTES);
    for (var tool : List.of("docker", "pack", "sudo")) {
      Files.createSymbolicLink(standIns.resolve(tool), buildTools);
    }

    copyTree(ACTIONS, workflowRevision.resolve(ACTIONS));
    createPullRequest();
  }

  private void createPullRequest() throws Exception {
    copyTree(BUILDPACK, pullRequest.resolve(BUILDPACK));
    Files.createSymbolicLink(pullRequest.resolve("mvnw"), buildTools);
    git(pullRequest, "init", "--quiet");
    commit();
    replaceActionsWithFailingCopies();
    commit();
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

  String earlierCommit() throws Exception {
    return git(pullRequest, "rev-parse", "HEAD~1");
  }

  void changeInPullRequest(Path script, String body) throws Exception {
    var file = pullRequest.resolve(script);
    ScriptCommand.writeFake(file.getParent(), file.getFileName().toString(), body);
    commit();
  }

  Scenario.ScenarioBuilder authorizedHead() throws Exception {
    return Scenario.builder()
        .authorizedRevision(head())
        .platform("linux/amd64")
        .revisionLabelSuffix("");
  }

  ScriptCommand.Result build(Scenario scenario) throws Exception {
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
                    scenario.platform(),
                    "revisionLabelSuffix",
                    scenario.revisionLabelSuffix(),
                    "runtimeFailure",
                    scenario.mediaChecksFail(),
                    "version",
                    "0.1.0-SNAPSHOT",
                    "contract",
                    "1.84.0.2")));
    var job = WorkflowDefinition.job("preview.yml", "build_preview");
    var context = new HashMap<String, String>();
    context.put("needs.authorize_preview.outputs.revision", scenario.authorizedRevision());
    context.put("github.repository", "streamarr/streamarr-transcode-worker");
    context.put("github.run_id", "123");
    context.put("github.run_attempt", "2");
    context.put("github.workspace", workspace.toString());
    context.put("runner.temp", runnerTemp.toString());
    var environment = resolve(WorkflowDefinition.map(job.get("env")), context);
    environment.forEach((name, value) -> context.put("env." + name, value));
    return new Runner(scenario, context, environment).run(WorkflowDefinition.steps(job));
  }

  Map<?, ?> builtImages() {
    return (Map<?, ?>) new ObjectMapper().readValue(state.toFile(), Map.class).get("images");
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

  private void commit() throws Exception {
    git(pullRequest, "add", "--all");
    git(
        pullRequest,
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

  /** The checkout holds {@code checkedOutRevision} when set, or else the workflow's ref. */
  @Builder
  record Scenario(
      String authorizedRevision,
      String checkedOutRevision,
      String platform,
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
      var inputs = resolve(WorkflowDefinition.map(step.get("with")), context);
      if (action.startsWith("$/")) {
        return runComposite(workflowRevision.resolve(action.substring(2)), inputs);
      }

      if (action.startsWith("./")) {
        return runComposite(workspace.resolve(action), inputs);
      }

      return switch (action.substring(0, action.indexOf('@'))) {
        case "actions/checkout" -> checkOut(inputs.getOrDefault("ref", ""));
        case "actions/upload-artifact" -> upload(inputs);
        case "actions/setup-java", "actions/setup-node", "buildpacks/github-actions/setup-pack" ->
            SUCCESS;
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
      // The action checks out the default branch when the ref is empty.
      var requested = ref.isEmpty() ? earlierCommit() : ref;
      var override = scenario.checkedOutRevision();
      git(workspace, "clone", "--quiet", pullRequest.toString(), ".");
      git(workspace, "checkout", "--quiet", override == null ? requested : override);
      return SUCCESS;
    }

    private ScriptCommand.Result upload(Map<String, String> inputs) throws IOException {
      var file = Path.of(inputs.get("path"));
      assertThat(file).as("the uploaded file").isRegularFile();
      var artifact = Files.createDirectory(artifacts.resolve(inputs.get("name")));
      Files.copy(file, artifact.resolve(file.getFileName()));
      return SUCCESS;
    }
  }
}

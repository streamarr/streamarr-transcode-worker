package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Renovate Configuration Tests")
class RenovateConfigurationTest {

  private static final String TOOLING_NODE_RELEASE = "buildpacks/ffmpeg/.nvmrc";
  private static final String NVENC_RECORDER = "src/test/fmp4-recorder/record-nvenc.sh";
  private static final String IMAGE_BUILD = ".github/actions/pack-build/build-worker-image.sh";

  @Test
  @DisplayName("Should follow the shared Streamarr policy when Renovate proposes updates")
  void shouldFollowTheSharedStreamarrPolicyWhenRenovateProposesUpdates() throws IOException {
    var renovate = renovate();

    assertThat(texts(renovate.path("extends")))
        .containsExactly("github>streamarr/streamarr-workflows:renovate-preset");
    assertThat(renovate.has("enabledManagers")).as("a manager allowlist").isFalse();
  }

  @Test
  @DisplayName(
      "Should move the tooling's Node release and the NVENC recorder's analysis image together"
          + " when Node is released")
  void shouldMoveTheToolingNodeReleaseAndTheNvencRecorderAnalysisImageTogetherWhenNodeIsReleased()
      throws IOException {
    var renovate = renovate();
    var release = Files.readString(Path.of(TOOLING_NODE_RELEASE));
    var manager = managerOf(renovate, TOOLING_NODE_RELEASE);

    assertThat(managerOf(renovate, NVENC_RECORDER)).as("the recorder's manager").isEqualTo(manager);
    assertThat(manager.path("depNameTemplate").asString()).isEqualTo("node");
    assertThat(manager.path("datasourceTemplate").asString())
        .as("one datasource, so neither pin can name a release the other lacks")
        .isEqualTo("docker");
    assertThat(extractions(manager, release))
        .singleElement()
        .satisfies(match -> assertThat(match.group("currentValue")).isEqualTo(release.strip()));
    assertThat(extractions(manager, Files.readString(Path.of(NVENC_RECORDER))))
        .singleElement()
        .satisfies(
            match -> {
              assertThat(match.group("currentValue")).isEqualTo(release.strip());
              assertThat(match.group("currentDigest")).matches("sha256:[a-f0-9]{64}");
            });
    assertThat(renovate.at("/nvm/enabled").isBoolean())
        .as("a setting for the nvm manager, whose Node releases can precede their images")
        .isTrue();
    assertThat(renovate.at("/nvm/enabled").asBoolean()).isFalse();
    assertThat(renovate.path("ignorePaths").isArray())
        .as("an ignore list replacing config:recommended's, which skips every test directory")
        .isTrue();
    assertThat(texts(renovate.path("ignorePaths")))
        .noneMatch(ignored -> ignores(ignored, NVENC_RECORDER))
        .noneMatch(ignored -> ignores(ignored, TOOLING_NODE_RELEASE));
  }

  @Test
  @DisplayName("Should update the Pack builder when Paketo publishes a new builder")
  void shouldUpdateThePackBuilderWhenPaketoPublishesANewBuilder() throws IOException {
    var manager = managerOf(renovate(), IMAGE_BUILD);

    assertThat(manager.path("datasourceTemplate").asString()).isEqualTo("docker");
    assertThat(extractions(manager, Files.readString(Path.of(IMAGE_BUILD))))
        .singleElement()
        .satisfies(
            match -> {
              assertThat(match.group("depName")).isEqualTo("paketobuildpacks/ubuntu-noble-builder");
              assertThat(match.group("currentValue")).matches("\\d+\\.\\d+\\.\\d+");
            });
  }

  @Test
  @DisplayName("Should propose each shared workflow commit when streamarr-workflows main moves")
  void shouldProposeEachSharedWorkflowCommitWhenStreamarrWorkflowsMainMoves() throws IOException {
    assertThat(sharedWorkflowReferences())
        .isNotEmpty()
        .allSatisfy(
            reference ->
                assertThat(reference)
                    .as("a full commit pin that Renovate follows to the head of main")
                    .matches("(- )?uses: streamarr/streamarr-workflows/\\S+@[a-f0-9]{40} # main"));
  }

  private static JsonNode renovate() throws IOException {
    return new ObjectMapper().readTree(Files.readString(Path.of("renovate.json")));
  }

  private static List<String> sharedWorkflowReferences() throws IOException {
    var references = new ArrayList<String>();
    try (var files = Files.walk(Path.of(".github"))) {
      for (var file : files.filter(RenovateConfigurationTest::isWorkflowDefinition).toList()) {
        Files.readAllLines(file).stream()
            .map(String::strip)
            .filter(line -> line.contains("streamarr/streamarr-workflows/"))
            .forEach(references::add);
      }
    }
    return references;
  }

  private static boolean isWorkflowDefinition(Path file) {
    var name = file.getFileName().toString();
    return name.endsWith(".yml") || name.endsWith(".yaml");
  }

  private static List<String> texts(JsonNode values) {
    return values.valueStream().map(JsonNode::asString).toList();
  }

  private static JsonNode managerOf(JsonNode renovate, String file) {
    var managers =
        renovate
            .path("customManagers")
            .valueStream()
            .filter(manager -> manages(manager, file))
            .toList();

    assertThat(managers).as("the custom managers of " + file).hasSize(1);
    return managers.getFirst();
  }

  // Renovate reads a pattern wrapped in slashes as a regular expression over the relative path.
  private static boolean manages(JsonNode manager, String file) {
    return texts(manager.path("managerFilePatterns")).stream()
        .map(pattern -> Pattern.compile(pattern.substring(1, pattern.lastIndexOf('/'))))
        .anyMatch(pattern -> pattern.matcher(file).find());
  }

  // Renovate applies every match string to the whole file, and each match is one dependency.
  private static List<MatchResult> extractions(JsonNode manager, String content) {
    return texts(manager.path("matchStrings")).stream()
        .flatMap(matchString -> Pattern.compile(matchString).matcher(content).results())
        .toList();
  }

  // Renovate ignores a file whose path contains an entry or matches it as a glob.
  private static boolean ignores(String ignored, String file) {
    return file.contains(ignored)
        || FileSystems.getDefault().getPathMatcher("glob:" + ignored).matches(Path.of(file));
  }
}

package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Renovate Configuration Tests")
class RenovateConfigurationTest {

  private static final String TOOLING_NODE_RELEASE = "buildpacks/ffmpeg/.nvmrc";
  private static final String NVENC_RECORDER = "src/test/fmp4-recorder/record-nvenc.sh";
  private static final String IMAGE_BUILD = ".github/actions/pack-build/build-worker-image.sh";

  @Test
  @DisplayName("Should track every dependency manager when Renovate proposes updates")
  void shouldTrackEveryDependencyManagerWhenRenovateProposesUpdates() throws IOException {
    var renovate = renovate();

    assertThat(renovate.has("enabledManagers")).as("a manager allowlist").isFalse();
    assertThat(texts(renovate.path("extends")))
        .contains("config:recommended", "helpers:pinGitHubActionDigests", "schedule:earlyMondays");
  }

  @ParameterizedTest
  @CsvSource({
    "patch,patch dependencies,true",
    "digest,patch dependencies,true",
    "minor,minor dependencies,false"
  })
  @DisplayName("Should group updates by type when dependencies move")
  void shouldGroupUpdatesByTypeWhenDependenciesMove(
      String updateType, String groupName, boolean automerge) throws IOException {
    var rules =
        renovate()
            .path("packageRules")
            .valueStream()
            .filter(candidate -> !candidate.has("matchDepNames"))
            .filter(candidate -> !candidate.has("matchPackageNames"))
            .filter(candidate -> texts(candidate.path("matchUpdateTypes")).contains(updateType))
            .toList();

    assertThat(rules)
        .singleElement()
        .satisfies(
            rule -> {
              assertThat(rule.path("groupName").asString()).isEqualTo(groupName);
              assertThat(rule.path("automerge").asBoolean(false)).isEqualTo(automerge);
            });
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

  private static JsonNode renovate() throws IOException {
    return new ObjectMapper().readTree(Files.readString(Path.of("renovate.json")));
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

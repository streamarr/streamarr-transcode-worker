package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.yaml.snakeyaml.Yaml;

@Tag("UnitTest")
@DisplayName("Pack Image Store Workflow Tests")
class PackImageStoreWorkflowTest {

  private static final String SWITCH_STEP = "Use Docker's classic image store";
  private static final String SWITCH_SCRIPT =
      ".github/actions/pack-build/use-classic-image-store.sh";

  @ParameterizedTest
  @CsvSource({
    "ci.yml, image",
    "publish-release.yml, build_release_images",
    "preview.yml, build_preview"
  })
  @DisplayName("Should switch Docker to its classic image store when a job builds with Pack")
  void shouldSwitchDockerToItsClassicImageStoreWhenAJobBuildsWithPack(
      String workflow, String jobName) throws IOException {
    var steps = steps(job(workflow, jobName));
    var switchStep =
        steps.stream().filter(step -> SWITCH_STEP.equals(step.get("name"))).findFirst();
    var setupPack =
        steps.stream()
            .filter(
                step ->
                    String.valueOf(step.get("uses"))
                        .startsWith("buildpacks/github-actions/setup-pack@"))
            .findFirst()
            .orElseThrow();

    assertThat(switchStep).isPresent();
    assertThat(switchStep.orElseThrow())
        .containsEntry("run", SWITCH_SCRIPT + " /etc/docker/daemon.json");
    assertThat(steps.indexOf(switchStep.orElseThrow())).isLessThan(steps.indexOf(setupPack));
    assertThat(Path.of(SWITCH_SCRIPT)).isExecutable();
  }

  @Test
  @DisplayName("Should verify both architectures on Ubuntu 26.04 when CI builds the worker image")
  void shouldVerifyBothArchitecturesOnUbuntu2604WhenCiBuildsTheWorkerImage() throws IOException {
    var image = job("ci.yml", "image");
    var matrix = map(map(image.get("strategy")).get("matrix"));

    assertThat(image).containsEntry("runs-on", "${{ matrix.runner }}");
    assertThat(matrix)
        .containsEntry(
            "include",
            List.of(
                Map.of("architecture", "amd64", "runner", "ubuntu-26.04"),
                Map.of("architecture", "arm64", "runner", "ubuntu-26.04-arm")));
  }

  private static Map<String, Object> job(String workflow, String name) throws IOException {
    Map<String, Object> parsed =
        new Yaml().load(Files.readString(Path.of(".github/workflows", workflow)));
    return map(map(parsed.get("jobs")).get(name));
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> steps(Map<String, Object> job) {
    return (List<Map<String, Object>>) job.get("steps");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }
}

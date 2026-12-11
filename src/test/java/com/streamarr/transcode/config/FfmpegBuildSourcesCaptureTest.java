package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Collectors;
import lombok.Builder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

@Tag("UnitTest")
@DisplayName("FFmpeg Build Sources Capture Tests")
class FfmpegBuildSourcesCaptureTest {

  private static final Path BUILDPACK = Path.of("buildpacks/ffmpeg");
  private static final Path CAPTURE =
      BUILDPACK.resolve("bin/capture-build-sources").toAbsolutePath();
  private static final String BUILD_SOURCES =
      """
      /opt/implib https://github.com/yugr/Implib.so a3e167cf978a5b8a38ec0f710d8c4331e8dcdd9a
      zvbi https://github.com/zapping-vbi/zvbi.git 41477c97c8edf7a01f1594b2a95b94f0117eed21
      """;

  @TempDir Path temporaryDirectory;

  @ParameterizedTest
  @CsvSource({"amd64,amd64", "x86_64,amd64", "arm64,arm64", "aarch64,arm64"})
  @DisplayName(
      "Should hand over the archive's build-source record under the digest it verified when the"
          + " archive verifies")
  void shouldHandOverTheArchivesBuildSourceRecordUnderTheDigestItVerifiedWhenTheArchiveVerifies(
      String architecture, String locked) throws Exception {
    var capture = capture(architecture);

    var result = capture.command().execute();

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(Files.readString(capture.verified()))
        .startsWith(lockValue(locked + "_sha256") + "  ")
        .endsWith("/" + lockValue(locked + "_asset") + "\n");
    assertThat(capture.buildSources())
        .containsExactly(
            capture
                .buildSourcesDirectory()
                .resolve("build-sources-" + lockValue(locked + "_sha256") + ".txt"));
    assertThat(capture.buildSources().getFirst()).hasContent(BUILD_SOURCES);
  }

  // A binary that ran could rewrite the record before it is handed over, so none leaves the
  // archive.
  @Test
  @DisplayName(
      "Should take nothing but the build-source record out of the archive when it verifies")
  void shouldTakeNothingButTheBuildSourceRecordOutOfTheArchiveWhenItVerifies() throws Exception {
    var capture = capture("arm64");

    var result = capture.command().execute();

    assertThat(result.exitCode()).as(result.output()).isZero();
    assertThat(Files.readAllLines(capture.extracted())).containsExactly("BUILD-SOURCES.txt");
  }

  @Test
  @DisplayName("Should write nothing when the locked archive checksum is incorrect")
  void shouldWriteNothingWhenTheLockedArchiveChecksumIsIncorrect() throws Exception {
    var capture = capture("amd64");

    var result = capture.command().environment("FAKE_SHA256_EXIT", "1").execute();

    assertThat(result.exitCode()).isNotZero();
    assertThat(capture.extracted()).doesNotExist();
    assertThat(capture.buildSources()).isEmpty();
  }

  @Test
  @DisplayName("Should write nothing when the locked archive carries no build-source record")
  void shouldWriteNothingWhenTheLockedArchiveCarriesNoBuildSourceRecord() throws Exception {
    var capture = capture("amd64");

    var result = capture.command().environment("FAKE_ARCHIVE_LACKS", "BUILD-SOURCES.txt").execute();

    assertThat(result.exitCode()).isNotZero();
    assertThat(capture.buildSources()).isEmpty();
  }

  @Test
  @DisplayName(
      "Should refuse to capture before downloading anything when no build-source directory is"
          + " named")
  void shouldRefuseToCaptureBeforeDownloadingAnythingWhenNoBuildSourceDirectoryIsNamed()
      throws Exception {
    var capture = capture("amd64");

    var result = capture.command().argument("--build-sources").argument("").execute();

    assertThat(result.exitCode()).as(result.output()).isEqualTo(2);
    assertThat(result.output()).contains("Usage:", "--build-sources DIRECTORY");
    assertThat(capture.requests()).doesNotExist();
  }

  @Test
  @DisplayName(
      "Should refuse to capture before downloading anything when the build-source directory does"
          + " not exist")
  void shouldRefuseToCaptureBeforeDownloadingAnythingWhenTheBuildSourceDirectoryDoesNotExist()
      throws Exception {
    var capture = capture("amd64");
    Files.delete(capture.buildSourcesDirectory());

    var result = capture.command().execute();

    assertThat(result.exitCode()).as(result.output()).isEqualTo(2);
    assertThat(result.output()).contains("Usage:", "--build-sources DIRECTORY");
    assertThat(capture.requests()).doesNotExist();
  }

  @Test
  @DisplayName("Should reject the architecture before downloading anything when it is unsupported")
  void shouldRejectTheArchitectureBeforeDownloadingAnythingWhenItIsUnsupported() throws Exception {
    var capture = capture("riscv64");

    var result = capture.command().execute();

    assertThat(result.exitCode()).isEqualTo(1);
    assertThat(result.output()).contains("Unsupported FFmpeg target architecture: riscv64");
    assertThat(capture.requests()).doesNotExist();
  }

  private CaptureFixture capture(String architecture) throws IOException {
    var repository = Files.createDirectories(temporaryDirectory.resolve("repository"));
    var buildpack = Files.createDirectories(repository.resolve(BUILDPACK));
    Files.copy(BUILDPACK.resolve("ffmpeg.lock"), buildpack.resolve("ffmpeg.lock"));
    var commands = Files.createDirectory(temporaryDirectory.resolve("commands"));
    var requests = temporaryDirectory.resolve("requests");
    var verified = temporaryDirectory.resolve("verified");
    var extracted = temporaryDirectory.resolve("extracted");
    var archivedBuildSources = temporaryDirectory.resolve("archived-build-sources");
    var buildSourcesDirectory =
        Files.createDirectory(temporaryDirectory.resolve("captured-build-sources"));
    Files.writeString(archivedBuildSources, BUILD_SOURCES);
    ScriptCommand.writeFake(
        commands,
        "curl",
        """
        while (( $# > 0 )); do
          case "$1" in
            --output)
              : >"$2"
              shift 2
              ;;
            https://*)
              printf '%s\\n' "$1" >>"${FAKE_REQUESTS}"
              shift
              ;;
            *)
              shift
              ;;
          esac
        done
        """);
    ScriptCommand.writeFake(
        commands,
        "sha256sum",
        """
        if [[ " $* " != *" --check "* ]]; then
          echo 'Reading a digest is not verifying one' >&2
          exit 1
        fi
        cat >"${FAKE_VERIFIED}"
        exit "${FAKE_SHA256_EXIT:-0}"
        """);
    ScriptCommand.writeFake(
        commands,
        "tar",
        """
        members=()
        while (( $# > 0 )); do
          case "$1" in
            --directory) directory="$2"; shift ;;
            --file) shift ;;
            --*) ;;
            *) members+=("$1") ;;
          esac
          shift
        done
        printf '%s\\n' "${members[@]}" >"${FAKE_EXTRACTED}"
        for member in "${members[@]}"; do
          if [[ "${member}" == "${FAKE_ARCHIVE_LACKS:-}" ]]; then
            echo "tar: ${member}: Not found in archive" >&2
            exit 2
          fi
        done
        cp "${FAKE_BUILD_SOURCES}" "${directory}/BUILD-SOURCES.txt"
        """);
    var command =
        ScriptCommand.of(CAPTURE)
            .argument("--root")
            .argument(repository.toString())
            .argument("--architecture")
            .argument(architecture)
            .argument("--build-sources")
            .argument(buildSourcesDirectory.toString())
            .prependPath(commands)
            .environment("FAKE_REQUESTS", requests.toString())
            .environment("FAKE_VERIFIED", verified.toString())
            .environment("FAKE_EXTRACTED", extracted.toString())
            .environment("FAKE_BUILD_SOURCES", archivedBuildSources.toString());
    return CaptureFixture.builder()
        .command(command)
        .buildSourcesDirectory(buildSourcesDirectory)
        .requests(requests)
        .verified(verified)
        .extracted(extracted)
        .build();
  }

  private static String lockValue(String key) throws IOException {
    var prefix = key + "=";
    return Files.readAllLines(BUILDPACK.resolve("ffmpeg.lock")).stream()
        .filter(line -> line.startsWith(prefix))
        .map(line -> line.substring(prefix.length()))
        .collect(Collectors.joining());
  }

  @Builder
  private record CaptureFixture(
      ScriptCommand command,
      Path buildSourcesDirectory,
      Path requests,
      Path verified,
      Path extracted) {

    private List<Path> buildSources() throws IOException {
      try (var files = Files.list(buildSourcesDirectory)) {
        return files.toList();
      }
    }
  }
}

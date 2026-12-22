package com.streamarr.transcode.config;

import static com.streamarr.transcode.config.WorkflowDefinition.map;
import static com.streamarr.transcode.config.WorkflowDefinition.workflow;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("UnitTest")
@DisplayName("Shared Publication Workflow Tests")
class SharedPublicationWorkflowTest {

  private static final Pattern SHARED_WORKFLOW =
      Pattern.compile(
          "streamarr/streamarr-workflows/\\.github/workflows/"
              + "(validate-release|publish-image|authorize-preview|publish-preview|preview-cleanup)\\.yml@(.+)");

  @Test
  @DisplayName(
      "Should call one shared revision when validating, publishing, previewing or removing images")
  void shouldCallOneSharedRevisionWhenValidatingPublishingPreviewingOrRemovingImages()
      throws IOException {
    var workflowsByCaller = new HashMap<String, String>();
    var revisionsByCaller = new HashMap<String, String>();
    for (var caller : callers().entrySet()) {
      var call = SHARED_WORKFLOW.matcher(caller.getValue());
      if (call.matches()) {
        workflowsByCaller.put(caller.getKey(), call.group(1));
        revisionsByCaller.put(caller.getKey(), call.group(2));
      }
    }

    assertThat(workflowsByCaller)
        .isEqualTo(
            Map.of(
                "ci.yml publish", "publish-image",
                "publish-release.yml validate_release", "validate-release",
                "publish-release.yml publish_release", "publish-image",
                "preview.yml authorize_preview", "authorize-preview",
                "preview.yml publish_preview", "publish-preview",
                "preview-cleanup.yml delete_preview_tag", "preview-cleanup"));
    assertThat(Set.copyOf(revisionsByCaller.values()))
        .as("the shared revision of %s", revisionsByCaller)
        .singleElement()
        .asString()
        .matches("[0-9a-f]{40}");
  }

  private static Map<String, String> callers() throws IOException {
    var callers = new HashMap<String, String>();
    try (var files = Files.list(Path.of(".github/workflows"))) {
      for (var file : files.map(Path::getFileName).map(Path::toString).toList()) {
        map(workflow(file).get("jobs"))
            .forEach((name, job) ->
                callers.put(file + " " + name, String.valueOf(map(job).get("uses"))));
      }
    }

    return callers;
  }
}

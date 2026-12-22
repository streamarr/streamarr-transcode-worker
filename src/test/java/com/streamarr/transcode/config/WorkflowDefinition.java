package com.streamarr.transcode.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;
import org.yaml.snakeyaml.Yaml;

/** Reads this repository's workflow and composite action files. */
final class WorkflowDefinition {

  private WorkflowDefinition() {}

  static Map<Object, Object> workflow(String fileName) throws IOException {
    return load(Path.of(".github/workflows", fileName));
  }

  static Map<Object, Object> load(Path file) throws IOException {
    return new Yaml().load(Files.readString(file));
  }

  static Map<String, Object> job(String workflowFileName, String name) throws IOException {
    var job = map(map(workflow(workflowFileName).get("jobs")).get(name));
    assertThat(job).as("job %s of %s", name, workflowFileName).isNotEmpty();
    return job;
  }

  static List<Map<String, Object>> actionSteps(Path actionDirectory) throws IOException {
    return steps(map(load(actionDirectory.resolve("action.yml")).get("runs")));
  }

  @SuppressWarnings("unchecked")
  static List<Map<String, Object>> steps(Map<String, Object> definition) {
    var steps = (List<Map<String, Object>>) definition.get("steps");
    return steps == null ? List.of() : steps;
  }

  /** Returns a step's inputs under lowercase names, because GitHub ignores the case of a name. */
  static Map<String, Object> inputs(Map<String, Object> step) {
    return map(step.get("with")).entrySet().stream()
        .collect(
            Collectors.toMap(
                input -> input.getKey().toLowerCase(Locale.ROOT), Map.Entry::getValue));
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> map(Object value) {
    return value == null ? Map.of() : (Map<String, Object>) value;
  }
}

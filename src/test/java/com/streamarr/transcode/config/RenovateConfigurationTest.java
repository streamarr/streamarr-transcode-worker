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
import java.util.stream.IntStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.xpath.XPathConstants;
import javax.xml.xpath.XPathExpressionException;
import javax.xml.xpath.XPathFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Tag("UnitTest")
@DisplayName("Renovate Configuration Tests")
class RenovateConfigurationTest {

  private static final String TOOLING_NODE_RELEASE = "buildpacks/ffmpeg/.nvmrc";
  private static final String NVENC_RECORDER = "src/test/fmp4-recorder/record-nvenc.sh";
  private static final String IMAGE_BUILD = ".github/actions/pack-build/build-worker-image.sh";
  private static final String JAVA_RELEASE = "java.version";
  private static final Pattern ANNOTATION =
      Pattern.compile("\\s?renovate: depName=[\\w.-]+:[\\w.-]+\\s*");
  // The nearest sibling before a property that is not indentation, when it is a comment.
  private static final String ADJACENT_COMMENT =
      "preceding-sibling::node()[not(self::text()) or normalize-space()][1][self::comment()]";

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

  @Test
  @DisplayName("Should track every Maven version property when Renovate reads the POM")
  void shouldTrackEveryMavenVersionPropertyWhenRenovateReadsThePom() throws Exception {
    var pom = pom();
    var references = elements(pom, "//version").stream().map(Node::getTextContent).toList();
    var projectProperties =
        elements(pom, "/project/properties/*").stream().map(Node::getNodeName).toList();
    var versionProperties =
        elements(pom, "//properties/*").stream()
            .filter(property -> property.getNodeName().endsWith(".version"))
            .filter(property -> !property.getNodeName().equals(JAVA_RELEASE))
            .toList();

    // Renovate's Maven manager resolves only the project's own properties, and only those that a
    // version in the POM references; the preset's annotation manager reads every other one.
    assertThat(versionProperties)
        .isNotEmpty()
        .allSatisfy(
            property -> {
              var name = property.getNodeName();
              var resolved =
                  projectProperties.contains(name) && references.contains("${" + name + "}");
              assertThat(annotated(property))
                  .as(
                      "a Renovate annotation on %s, which the Maven manager resolves: %s",
                      name, resolved)
                  .isNotEqualTo(resolved);
            });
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

  private static Document pom() throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    return factory.newDocumentBuilder().parse(Path.of("pom.xml").toFile());
  }

  private static List<Node> elements(Node context, String expression)
      throws XPathExpressionException {
    var found =
        (NodeList)
            XPathFactory.newInstance()
                .newXPath()
                .evaluate(expression, context, XPathConstants.NODESET);
    return IntStream.range(0, found.getLength()).mapToObj(found::item).toList();
  }

  private static boolean annotated(Node property) throws XPathExpressionException {
    return elements(property, ADJACENT_COMMENT).stream()
        .anyMatch(comment -> ANNOTATION.matcher(comment.getTextContent()).matches());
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

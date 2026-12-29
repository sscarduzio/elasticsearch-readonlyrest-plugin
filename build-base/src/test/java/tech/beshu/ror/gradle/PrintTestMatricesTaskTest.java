/*
 *    This file is part of ReadonlyREST.
 *
 *    ReadonlyREST is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU General Public License as published by
 *    the Free Software Foundation, either version 3 of the License, or
 *    (at your option) any later version.
 *
 *    ReadonlyREST is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU General Public License for more details.
 *
 *    You should have received a copy of the GNU General Public License
 *    along with ReadonlyREST.  If not, see http://www.gnu.org/licenses/
 */

package tech.beshu.ror.gradle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import tech.beshu.ror.gradle.utils.ChangedEsVersions.ModuleVersion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

class PrintTestMatricesTaskTest {

  // --- asJsonArray ---

  @Test
  void anEmptyListGivesAnEmptyArray() {
    assertEquals("[]", PrintTestMatricesTask.asJsonArray(Collections.emptyList()));
  }

  @Test
  void oneModuleGivesOneElement() {
    assertEquals(
        "[\"es94x\"]", PrintTestMatricesTask.asJsonArray(Collections.singletonList("es94x")));
  }

  @Test
  void severalModulesKeepTheirOrder() {
    assertEquals(
        "[\"es94x\",\"es90x\",\"es818x\"]",
        PrintTestMatricesTask.asJsonArray(Arrays.asList("es94x", "es90x", "es818x")));
  }

  // --- the name -> selection table ---
  //
  // A swapped line ships a draft PR that runs the full Linux matrix, and nothing reports it.

  @Test
  void everyMatrixTakesItsOwnSelection() {
    Map<String, List<String>> matrices = PrintTestMatricesTask.matricesFor(threeMajors());

    assertEquals(
        List.of(
            "es99x", "es98x", "es97x", "es96x", "es95x", "es94x", "es93x", "es92x", "es91x",
            "es90x", "es82x", "es81x", "es80x", "es61x", "es60x"),
        matrices.get("linux_it_full"));
    assertEquals(
        List.of("es99x", "es94x", "es90x", "es82x", "es80x", "es61x", "es60x"),
        matrices.get("linux_it_pr_ready"));
    assertEquals(List.of("es99x", "es82x", "es61x"), matrices.get("linux_it_pr_draft"));

    assertEquals(
        List.of(
            "es99x", "es98x", "es97x", "es96x", "es95x", "es94x", "es93x", "es92x", "es91x",
            "es90x", "es82x", "es81x", "es80x"),
        matrices.get("win_it_full"));
    assertEquals(
        List.of("es99x", "es90x", "es82x", "es80x"), matrices.get("win_it_master_or_develop"));
    assertEquals(List.of("es99x", "es82x"), matrices.get("win_it_pr_ready"));

    assertEquals(List.of("es99x", "es82x"), matrices.get("e2e_full"));
  }

  @Test
  void onlyTheLinuxMatricesCoverEs6() {
    PrintTestMatricesTask.matricesFor(threeMajors())
        .forEach(
            (name, modules) -> {
              boolean coversEs6 = modules.stream().anyMatch(module -> module.startsWith("es6"));
              assertEquals(name.startsWith("linux_"), coversEs6, name + " and ES 6");
            });
  }

  @Test
  void theTableHoldsTheSevenNamesTheWorkflowReads() {
    assertEquals(
        List.of(
            "linux_it_full",
            "linux_it_pr_ready",
            "linux_it_pr_draft",
            "win_it_full",
            "win_it_master_or_develop",
            "win_it_pr_ready",
            "e2e_full"),
        List.copyOf(PrintTestMatricesTask.matricesFor(threeMajors()).keySet()));
  }

  // --- the changed ES versions of a ready PR ---

  @Test
  void aVersionThatThePrAddsGetsARow() {
    Map<String, List<String>> base = Map.of("es99x", List.of("9.9.0"), "es95x", List.of("9.5.0"));
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0");
    addModule(root, "es95x", "9.5.0, 9.5.1");

    assertEquals(
        List.of(new ModuleVersion("es95x", "9.5.1")),
        PrintTestMatricesTask.e2eChangedVersions(root, base));
  }

  // e2e_full tests the newest version of es99x already, so a second leg would test it twice.
  @Test
  void aVersionThatAnE2eModuleTestsGetsNoRow() {
    Map<String, List<String>> base = Map.of("es99x", List.of("9.9.0"));
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0, 9.9.1");

    assertEquals(List.of(), PrintTestMatricesTask.e2eChangedVersions(root, base));
  }

  // e2e_full tests only the newest version of es99x, so an older added version needs its own leg.
  @Test
  void aVersionThatAnE2eModuleDoesNotTestGetsARow() {
    Map<String, List<String>> base = Map.of("es99x", List.of("9.9.0"));
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0, 9.9.1, 9.9.2");

    assertEquals(
        List.of(new ModuleVersion("es99x", "9.9.1")),
        PrintTestMatricesTask.e2eChangedVersions(root, base));
  }

  // TestMatrixPolicy runs no test on es714x, to save runner minutes.
  @Test
  void aVersionOfAnUntestedModuleGetsNoRow() {
    Map<String, List<String>> base =
        Map.of("es99x", List.of("9.9.0"), "es714x", List.of("7.14.0"), "es717x", List.of("7.17.0"));
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0");
    addModule(root, "es717x", "7.17.0");
    addModule(root, "es714x", "7.14.0, 7.14.3");

    assertEquals(List.of(), PrintTestMatricesTask.e2eChangedVersions(root, base));
  }

  @Test
  void anEs6VersionGetsNoRow() {
    Map<String, List<String>> base = Map.of("es99x", List.of("9.9.0"), "es61x", List.of("6.1.0"));
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0");
    addModule(root, "es61x", "6.1.0, 6.1.1");
    addModule(root, "es60x", "6.0.0");

    assertEquals(List.of(), PrintTestMatricesTask.e2eChangedVersions(root, base));
  }

  @Test
  void eachRowHoldsItsNameAndItsVersion() {
    assertEquals("[]", PrintTestMatricesTask.asJsonRows(List.of()));
    assertEquals(
        "[{\"JOB_SUFFIX\":\"es95x\",\"ELK_VERSION\":\"9.5.10\"},"
            + "{\"JOB_SUFFIX\":\"8.19.27\",\"ELK_VERSION\":\"8.19.27\"}]",
        PrintTestMatricesTask.asJsonRows(
            List.of(
                new PrintTestMatricesTask.E2eRow("es95x", "9.5.10"),
                new PrintTestMatricesTask.E2eRow("8.19.27", "8.19.27"))));
  }

  @Test
  void anE2eModuleTestsItsNewestVersion() {
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es99x", "9.9.0, 9.9.1");

    assertEquals(
        List.of(new PrintTestMatricesTask.E2eRow("es99x", "9.9.1")),
        PrintTestMatricesTask.e2eFullRows(root, List.of("es99x")));
  }

  // --- the files ci.yml reads ---

  // Literal JSON on the right, never asJsonArray: a test that builds the expected text with the
  // code under test passes every change to that code.
  @Test
  void theTaskWritesTheJsonEveryMatrixFileHolds() throws Exception {
    Map<String, String> expected =
        Map.of(
            "linux_it_full",
                "[\"es99x\",\"es98x\",\"es97x\",\"es96x\",\"es95x\",\"es94x\",\"es93x\","
                    + "\"es92x\",\"es91x\",\"es90x\",\"es82x\",\"es81x\",\"es80x\",\"es61x\",\"es60x\"]",
            "linux_it_pr_ready",
                "[\"es99x\",\"es94x\",\"es90x\",\"es82x\",\"es80x\",\"es61x\",\"es60x\"]",
            "linux_it_pr_draft", "[\"es99x\",\"es82x\",\"es61x\"]",
            "win_it_full",
                "[\"es99x\",\"es98x\",\"es97x\",\"es96x\",\"es95x\",\"es94x\",\"es93x\","
                    + "\"es92x\",\"es91x\",\"es90x\",\"es82x\",\"es81x\",\"es80x\"]",
            "win_it_master_or_develop", "[\"es99x\",\"es90x\",\"es82x\",\"es80x\"]",
            "win_it_pr_ready", "[\"es99x\",\"es82x\"]",
            "e2e_full",
                "[{\"JOB_SUFFIX\":\"es99x\",\"ELK_VERSION\":\"9.9.0\"},"
                    + "{\"JOB_SUFFIX\":\"es82x\",\"ELK_VERSION\":\"8.2.0\"}]",
            "e2e_pr_changed_versions", "[]");

    assertEquals(expected, writtenMatrixFiles(threeMajors()));
  }

  // The empty case reaches the file too, and `[]` is the text `discover` wraps into the
  // `{"include":[]}` that every fan-out guard compares against.
  @Test
  void aProjectWithNoEsModuleWritesEmptyArrays() throws Exception {
    Map<String, String> written = writtenMatrixFiles(ProjectBuilder.builder().build());

    assertEquals(8, written.size());
    written.forEach((name, json) -> assertEquals("[]", json, name));
  }

  // A run without the changed versions would pass without a test of them.
  @Test
  void aPrBaseCommitThatTheCloneDoesNotHaveFailsTheTaskAndWritesNoMatrix() {
    Project root = ProjectBuilder.builder().build();
    root.getExtensions()
        .getExtraProperties()
        .set("prBaseCommit", "0000000000000000000000000000000000000000");

    GradleException failure =
        assertThrows(
            GradleException.class,
            () ->
                root.getTasks()
                    .create("printTestMatricesUnderTest", PrintTestMatricesTask.class)
                    .printMatrices());

    assertTrue(failure.getMessage().contains("no PR base commit"), failure.getMessage());
    assertFalse(
        Files.exists(
            root.getLayout()
                .getBuildDirectory()
                .get()
                .getAsFile()
                .toPath()
                .resolve("ci-matrices")));
  }

  private static Map<String, String> writtenMatrixFiles(Project root) throws Exception {
    root.getTasks()
        .create("printTestMatricesUnderTest", PrintTestMatricesTask.class)
        .printMatrices();
    Path dir =
        root.getLayout().getBuildDirectory().get().getAsFile().toPath().resolve("ci-matrices");
    Map<String, String> written = new LinkedHashMap<>();
    try (Stream<Path> files = Files.list(dir)) {
      for (Path file : files.sorted().toList()) {
        String name = file.getFileName().toString();
        assertTrue(name.endsWith(".json"), name);
        written.put(
            name.substring(0, name.length() - ".json".length()), Files.readString(file).strip());
      }
    }
    return written;
  }

  // ES 9 holds ten modules, the size at which READY_PR adds a middle module. Below that it gives
  // the same answer as OLDEST_AND_NEWEST, and a swap of the two would pass unseen. ES 6 shows which
  // matrices skip a major.
  private static Project threeMajors() {
    Project root = ProjectBuilder.builder().build();
    addModule(root, "es90x", "9.0.0");
    addModule(root, "es91x", "9.1.0");
    addModule(root, "es92x", "9.2.0");
    addModule(root, "es93x", "9.3.0");
    addModule(root, "es94x", "9.4.0");
    addModule(root, "es95x", "9.5.0");
    addModule(root, "es96x", "9.6.0");
    addModule(root, "es97x", "9.7.0");
    addModule(root, "es98x", "9.8.0");
    addModule(root, "es99x", "9.9.0");
    addModule(root, "es80x", "8.0.0");
    addModule(root, "es81x", "8.1.0");
    addModule(root, "es82x", "8.2.0");
    addModule(root, "es60x", "6.0.0");
    addModule(root, "es61x", "6.1.0");
    return root;
  }

  private static void addModule(Project root, String name, String supportedEsVersions) {
    Project module = ProjectBuilder.builder().withName(name).withParent(root).build();
    module.getExtensions().getExtraProperties().set("supportedEsVersions", supportedEsVersions);
  }
}

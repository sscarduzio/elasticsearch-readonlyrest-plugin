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

import org.gradle.api.DefaultTask;
import org.gradle.api.Project;
import org.gradle.api.tasks.TaskAction;
import tech.beshu.ror.gradle.utils.ChangedEsVersions;
import tech.beshu.ror.gradle.utils.ChangedEsVersions.ModuleVersion;
import tech.beshu.ror.gradle.utils.EsModuleFinder;
import tech.beshu.ror.gradle.utils.TestMatrixPolicy;
import tech.beshu.ror.gradle.utils.TestMatrixPolicy.Selection;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Builds every test matrix from the modules that exist, so a new module needs no edit: printed as
 * {@code name=[...]} for humans, AND written to {@code build/ci-matrices/<name>.json} for the
 * workflow. The workflow must read the files — never parse the stdout, which any
 * configuration-time build-script logging can pollute even under {@code --quiet}.
 *
 * <p>This task decides what each matrix holds, never which matrix a run takes.
 * Usage: {@code ./gradlew printTestMatrices --quiet [-PprBaseCommit=<sha>]}
 */
public class PrintTestMatricesTask extends DefaultTask {

  /**
   * ROR supports no Windows or Kibana stack on ES 6, so the Windows and e2e matrices skip it. The
   * Linux integration tests still cover it.
   */
  private static final Set<Integer> NO_WINDOWS_OR_E2E = Collections.singleton(6);

  private static final Set<Integer> EVERY_MAJOR = Collections.emptySet();

  /** The commit that a PR starts from. Without it, no ES version is a changed one. */
  private static final String PR_BASE_COMMIT = "prBaseCommit";

  @TaskAction
  public void printMatrices() {
    matricesFor(getProject())
        .forEach(
            (name, modules) -> {
              String json = asJsonArray(modules);
              System.out.println(name + "=" + json);
              writeMatrixFile(name, json);
            });
    String changedVersions = asJsonRows(e2ePrChangedVersions());
    System.out.println("e2e_pr_changed_versions=" + changedVersions);
    writeMatrixFile("e2e_pr_changed_versions", changedVersions);
  }

  private List<ModuleVersion> e2ePrChangedVersions() {
    Project rootProject = getProject();
    Object commit = rootProject.findProperty(PR_BASE_COMMIT);
    if (commit == null || commit.toString().isBlank()) {
      return List.of();
    }
    Optional<Map<String, List<String>>> baseVersions =
        ChangedEsVersions.versionsAt(
            rootProject.getRootDir().toPath(),
            commit.toString(),
            EsModuleFinder.esVersionsByModule(rootProject).keySet());
    if (baseVersions.isEmpty()) {
      // Quiet, not warn: `discover` runs gradle with -q, and that hides a warning.
      getLogger()
          .quiet(
              "WARNING: the clone has no PR base commit {}. No changed ES version gets an e2e leg.",
              commit);
      return List.of();
    }
    return e2eChangedVersions(rootProject, baseVersions.get());
  }

  /**
   * The ES versions that HEAD adds since the base, each with its module. A version is left out when
   * the e2e matrix cannot test its major, or when a module of {@code e2e_full} already tests it.
   */
  static List<ModuleVersion> e2eChangedVersions(
      Project rootProject, Map<String, List<String>> baseVersions) {
    Map<String, List<String>> headVersions = EsModuleFinder.esVersionsByModule(rootProject);
    List<String> e2eModules = matricesFor(rootProject).get("e2e_full");
    return ChangedEsVersions.addedSince(baseVersions, headVersions).stream()
        .filter(
            changed ->
                !NO_WINDOWS_OR_E2E.contains(EsModuleFinder.majorVersionOf(changed.esVersion())))
        .filter(
            changed -> {
              List<String> moduleVersions = headVersions.get(changed.esModule());
              String newest = moduleVersions.get(moduleVersions.size() - 1);
              return !(e2eModules.contains(changed.esModule())
                  && newest.equals(changed.esVersion()));
            })
        .toList();
  }

  /** Which selection each matrix name takes, and which majors it skips. */
  static Map<String, List<String>> matricesFor(Project rootProject) {
    Map<String, List<String>> matrices = new LinkedHashMap<>();
    matrices.put("linux_it_full", modulesFor(rootProject, Selection.ALL, EVERY_MAJOR));
    matrices.put("linux_it_pr_ready", modulesFor(rootProject, Selection.READY_PR, EVERY_MAJOR));
    matrices.put("linux_it_pr_draft", modulesFor(rootProject, Selection.NEWEST, EVERY_MAJOR));
    matrices.put("win_it_full", modulesFor(rootProject, Selection.ALL, NO_WINDOWS_OR_E2E));
    matrices.put(
        "win_it_master_or_develop",
        modulesFor(rootProject, Selection.OLDEST_AND_NEWEST, NO_WINDOWS_OR_E2E));
    matrices.put("win_it_pr_ready", modulesFor(rootProject, Selection.NEWEST, NO_WINDOWS_OR_E2E));
    matrices.put("e2e_full", modulesFor(rootProject, Selection.NEWEST, NO_WINDOWS_OR_E2E));
    return matrices;
  }

  private static List<String> modulesFor(
      Project rootProject, Selection selection, Set<Integer> skippedMajors) {
    return TestMatrixPolicy.modulesFor(rootProject, selection, skippedMajors);
  }

  // An empty list must give [], because `discover` wraps it into the {"include":[]} that every
  // fan-out guard compares against, and a matrix GitHub never sees is the only way to skip the job.
  // [""] gives one row with an empty module name, and that leg fails on an unknown task.
  static String asJsonArray(List<String> modules) {
    if (modules.isEmpty()) {
      return "[]";
    }
    return modules.stream().collect(Collectors.joining("\",\"", "[\"", "\"]"));
  }

  /** One JSON object per version, with the keys {@code ES_MODULE} and {@code ELK_VERSION}. */
  static String asJsonRows(List<ModuleVersion> versions) {
    return versions.stream()
        .map(
            version ->
                "{\"ES_MODULE\":\""
                    + version.esModule()
                    + "\",\"ELK_VERSION\":\""
                    + version.esVersion()
                    + "\"}")
        .collect(Collectors.joining(",", "[", "]"));
  }

  private void writeMatrixFile(String name, String json) {
    Path outputFile =
        getProject()
            .getLayout()
            .getBuildDirectory()
            .file("ci-matrices/" + name + ".json")
            .get()
            .getAsFile()
            .toPath();
    try {
      Files.createDirectories(outputFile.getParent());
      Files.write(outputFile, Collections.singletonList(json));
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot write " + outputFile, e);
    }
  }
}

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

package tech.beshu.ror.gradle.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tech.beshu.ror.gradle.utils.ChangedEsVersions.ModuleVersion;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

class ChangedEsVersionsTest {

  // --- addedSince ---

  @Test
  void aNewVersionIsAdded() {
    assertEquals(
        List.of(new ModuleVersion("es94x", "9.5.9"), new ModuleVersion("es818x", "8.19.27")),
        ChangedEsVersions.addedSince(
            Map.of("es94x", List.of("9.5.8", "9.6.0"), "es818x", List.of("8.19.26")),
            Map.of(
                "es94x", List.of("9.5.8", "9.5.9", "9.6.0"),
                "es818x", List.of("8.19.26", "8.19.27"))));
  }

  @Test
  void aVersionThatMovesToAnotherModuleIsAdded() {
    assertEquals(
        List.of(new ModuleVersion("es95x", "9.5.9")),
        ChangedEsVersions.addedSince(
            Map.of("es94x", List.of("9.5.8", "9.5.9")),
            Map.of("es94x", List.of("9.5.8"), "es95x", List.of("9.5.9"))));
  }

  @Test
  void aRemovedVersionAndNoChangeAddNothing() {
    Map<String, List<String>> versions = Map.of("es94x", List.of("9.5.8", "9.5.9"));
    assertEquals(List.of(), ChangedEsVersions.addedSince(versions, versions));
    assertEquals(
        List.of(), ChangedEsVersions.addedSince(versions, Map.of("es94x", List.of("9.5.8"))));
  }

  // --- versionsAt ---

  @Test
  void theVersionsOfEachModuleComeFromItsGradlePropertiesAtTheCommit(@TempDir Path repository)
      throws Exception {
    git(repository, "init", "-q");
    Files.createDirectories(repository.resolve("es94x"));
    // The backslash continues the property on the next line, as in the real files.
    Files.writeString(
        repository.resolve("es94x/gradle.properties"),
        "supportedEsVersions=\\\n  9.5.8, \\\n  9.6.0\n");
    git(repository, "add", "-A");
    git(repository, "-c", "user.email=t@example.com", "-c", "user.name=t", "commit", "-qm", "base");
    String base = gitOutput(repository, "rev-parse", "HEAD");

    assertEquals(
        Optional.of(Map.of("es94x", List.of("9.5.8", "9.6.0"))),
        ChangedEsVersions.versionsAt(repository, base, List.of("es94x", "es95x")));
  }

  @Test
  void aCommitThatTheCloneDoesNotHaveGivesNoVersions(@TempDir Path repository) throws Exception {
    git(repository, "init", "-q");
    assertEquals(
        Optional.empty(),
        ChangedEsVersions.versionsAt(
            repository, "1111111111111111111111111111111111111111", List.of("es94x")));
  }

  private static void git(Path repository, String... arguments) throws Exception {
    Process process = start(repository, arguments);
    assertEquals(0, process.waitFor(), "git " + String.join(" ", arguments));
  }

  private static String gitOutput(Path repository, String... arguments) throws Exception {
    Process process = start(repository, arguments);
    String stdout =
        new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
    assertEquals(0, process.waitFor(), "git " + String.join(" ", arguments));
    return stdout;
  }

  private static Process start(Path repository, String... arguments) throws IOException {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    return new ProcessBuilder(command).directory(repository.toFile()).start();
  }
}

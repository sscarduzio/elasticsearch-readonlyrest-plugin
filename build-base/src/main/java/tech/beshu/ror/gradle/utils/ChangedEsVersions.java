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

import java.io.IOException;
import java.io.StringReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

/** The ES versions that a change adds to the ES modules. */
public final class ChangedEsVersions {

  private ChangedEsVersions() {}

  /** One ES version, and the module that supports it. */
  public record ModuleVersion(String esModule, String esVersion) {}

  /**
   * The versions that a module supports at HEAD and did not support at the base: a new version, or
   * a version that another module supported. Newest first.
   *
   * @param baseVersions the versions of each module at the base. A module that the base does not
   *     have is not a key.
   * @param headVersions the versions of each module at HEAD
   */
  public static List<ModuleVersion> addedSince(
      Map<String, List<String>> baseVersions, Map<String, List<String>> headVersions) {
    return headVersions.entrySet().stream()
        .flatMap(
            module ->
                module.getValue().stream()
                    .filter(
                        version ->
                            !baseVersions
                                .getOrDefault(module.getKey(), List.of())
                                .contains(version))
                    .map(version -> new ModuleVersion(module.getKey(), version)))
        .sorted(
            Comparator.comparing(ModuleVersion::esVersion, EsVersions.VERSION_COMPARATOR)
                .reversed())
        .toList();
  }

  /**
   * The {@code supportedEsVersions} of each module at a commit, read with git. A module whose
   * {@code gradle.properties} the commit does not have is not a key.
   *
   * @return empty when the clone does not have the commit
   */
  public static Optional<Map<String, List<String>>> versionsAt(
      Path repositoryRoot, String commit, Collection<String> esModules) {
    if (git(repositoryRoot, "cat-file", "-e", commit + "^{commit}").isEmpty()) {
      return Optional.empty();
    }
    Map<String, List<String>> versions = new LinkedHashMap<>();
    for (String esModule : esModules) {
      git(repositoryRoot, "show", commit + ":" + esModule + "/gradle.properties")
          .map(ChangedEsVersions::supportedEsVersionsOf)
          .ifPresent(moduleVersions -> versions.put(esModule, moduleVersions));
    }
    return Optional.of(versions);
  }

  private static List<String> supportedEsVersionsOf(String gradleProperties) {
    Properties properties = new Properties();
    try {
      properties.load(new StringReader(gradleProperties));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return EsVersions.splitVersionCsv(properties.getProperty("supportedEsVersions", ""));
  }

  /** The stdout of a git command, or empty when git exits with an error. */
  private static Optional<String> git(Path repositoryRoot, String... arguments) {
    List<String> command = new ArrayList<>(List.of("git"));
    command.addAll(List.of(arguments));
    try {
      Process process =
          new ProcessBuilder(command)
              .directory(repositoryRoot.toFile())
              .redirectError(ProcessBuilder.Redirect.DISCARD)
              .start();
      String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      return process.waitFor() == 0 ? Optional.of(stdout) : Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("Cannot run " + command, e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while running " + command, e);
    }
  }
}

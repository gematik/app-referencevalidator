/*-
 * #%L
 * Reference Validator Library
 * %%
 * Copyright (C) 2024 - 2026 gematik GmbH
 * %%
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 * *******
 *
 * For additional notes and disclaimer from gematik and in case of changes
 * by gematik, find details in the "Readme" file.
 * #L%
 */
package de.gematik.refv.lib.package_resolver.entity;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Objects;
import org.jspecify.annotations.NonNull;

/**
 * Defines the resolved package that has been retrieved and loaded.
 *
 * @param id the Package ID
 * @param packagePath the path to the package on the file system, as an extracted directory or a
 *     {@code .tgz} archive
 * @param dependencies the list of dependencies
 */
public record ResolvedPackage(
    @NonNull PackageId id, @NonNull Path packagePath, @NonNull List<PackageId> dependencies) {

  public ResolvedPackage {
    Objects.requireNonNull(id);
    Objects.requireNonNull(packagePath);
    dependencies = List.copyOf(Objects.requireNonNull(dependencies));

    boolean isDirectory = Files.isDirectory(packagePath);
    boolean isArchive = isTgzArchive(packagePath);
    if (!isDirectory && !isArchive) {
      throw new IllegalArgumentException(
          "The provided path is neither a valid directory nor a .tgz package archive");
    }
  }

  /**
   * Returns whether this resolved package points to a compressed {@code .tgz} archive rather than
   * an extracted directory.
   */
  public boolean isArchive() {
    return isTgzArchive(packagePath);
  }

  private static boolean isTgzArchive(Path path) {
    var fileName = path.getFileName();
    return Files.isRegularFile(path)
        && fileName != null
        && fileName.toString().endsWith(LocalArchive.ARCHIVE_PACKAGE_EXTENSION);
  }
}

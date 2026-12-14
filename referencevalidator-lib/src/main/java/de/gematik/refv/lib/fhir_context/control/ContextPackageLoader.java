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
package de.gematik.refv.lib.fhir_context.control;

import de.gematik.refv.lib.exceptions.InitializationException;
import de.gematik.refv.lib.exceptions.PackageDownloadException;
import de.gematik.refv.lib.exceptions.PackageLoadFailedException;
import de.gematik.refv.lib.exceptions.SnapshotGenerationException;
import de.gematik.refv.lib.package_resolver.entity.ResolvedPackage;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.hl7.fhir.model.core.CanonicalResource;
import org.hl7.fhir.model.core.Resource;
import org.hl7.fhir.model.core.StructureDefinition;
import org.hl7.fhir.model.core.VersionResolutionRules;
import org.hl7.fhir.standalone.context.SimpleWorkerContext;
import org.hl7.fhir.utilities.npm.FilesystemPackageCacheManager;
import org.hl7.fhir.utilities.npm.NpmPackage;
import org.hl7.fhir.validation.ValidationEngine;
import org.hl7.fhir.validation.ValidatorUtils;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Loads a given set of {@link ResolvedPackage} in an existing FHIR Worker or Validation Context.
 */
final class ContextPackageLoader {

  private static final Logger log = LoggerFactory.getLogger(ContextPackageLoader.class);
  private static final String PACKAGE_FOLDER = "package";
  private static final String PACKAGE_MANIFEST = "package.json";
  private static final int STREAM_BUFFER_SIZE = 64 * 1024;

  private ContextPackageLoader() {}

  static void loadPackageInContext(
      @NonNull ValidationEngine validationEngine, @NonNull ResolvedPackage fhirPackage) {
    loadPackageInContext(validationEngine.getContext(), fhirPackage, pcmOf(validationEngine), null);
  }

  static void loadPackageInContext(
      @NonNull SimpleWorkerContext workerContext,
      @NonNull ResolvedPackage fhirPackage,
      @Nullable FilesystemPackageCacheManager packageManager,
      @Nullable Map<ArchiveCacheKey, NpmPackage> archiveCache) {
    final var npmPackage = loadAsNpmPackage(fhirPackage, packageManager, archiveCache);
    try {
      final var pkgId = npmPackage.id();
      final var pkgVersion = npmPackage.version();
      if (workerContext.hasPackage(pkgId, pkgVersion)) {
        log.debug("Package {}#{} already in context", pkgId, pkgVersion);
        return;
      }
      log.debug("Loading Package {}#{} in FHIR Context", pkgId, pkgVersion);
      final var loader =
          ValidatorUtils.loaderForVersion(
              workerContext.getModelContext(),
              Objects.requireNonNullElse(npmPackage.fhirVersion(), workerContext.getFHIRVersion()));
      workerContext.loadFromPackage(npmPackage, loader, false);
    } catch (IOException ignored) {
      throw new InitializationException("Failed to load package " + fhirPackage.id().coordinates());
    }
  }

  static void loadPackagesInContext(
      @NonNull ValidationEngine validationEngine,
      @NonNull Collection<ResolvedPackage> fhirPackages) {
    loadPackagesInContext(
        validationEngine.getContext(), fhirPackages, pcmOf(validationEngine), null);
  }

  static void loadPackagesInContext(
      @NonNull SimpleWorkerContext workerContext,
      @NonNull Collection<ResolvedPackage> fhirPackages,
      @Nullable FilesystemPackageCacheManager packageManager,
      @Nullable Map<ArchiveCacheKey, NpmPackage> archiveCache) {
    if (fhirPackages.isEmpty()) {
      log.debug("No package set supplied, skipping import");
      return;
    }
    for (final var resolvedPackage : fhirPackages) {
      loadPackageInContext(workerContext, resolvedPackage, packageManager, archiveCache);
    }
    log.debug("Preparing FHIR Context with loaded dependencies");
  }

  static void loadGeneratedPackagesInContext(
      ValidationEngine engine, Collection<ResolvedPackage> packages) throws IOException {
    loadGeneratedPackagesInContext(engine.getContext(), packages, pcmOf(engine), null);
  }

  private static @Nullable FilesystemPackageCacheManager pcmOf(ValidationEngine validationEngine) {
    try {
      return validationEngine.getPcm();
    } catch (IOException e) {
      throw new InitializationException("Failed to access package cache manager", e);
    }
  }

  static void loadGeneratedPackagesInContext(
      SimpleWorkerContext workerContext,
      Collection<ResolvedPackage> packages,
      @Nullable FilesystemPackageCacheManager packageManager,
      @Nullable Map<ArchiveCacheKey, NpmPackage> archiveCache)
      throws IOException {
    for (var generated : packages) {
      if (!workerContext.hasPackage(generated.id().name(), generated.id().version())) {
        loadPackageInContext(workerContext, generated, packageManager, archiveCache);
        continue;
      }
      verifyGeneratedPackageMatchesLoadedResources(
          workerContext, generated, packageManager, archiveCache);
    }
  }

  private static void verifyGeneratedPackageMatchesLoadedResources(
      SimpleWorkerContext workerContext,
      ResolvedPackage generated,
      @Nullable FilesystemPackageCacheManager packageManager,
      @Nullable Map<ArchiveCacheKey, NpmPackage> archiveCache)
      throws IOException {
    var npm = loadAsNpmPackage(generated, packageManager, archiveCache);
    for (var name : npm.listResources(SimpleWorkerContext.defaultTypesToLoad())) {
      verifyGeneratedResourceMatchesLoadedResource(workerContext, generated, npm, name);
    }
  }

  private static void verifyGeneratedResourceMatchesLoadedResource(
      SimpleWorkerContext workerContext, ResolvedPackage generated, NpmPackage npm, String name)
      throws IOException {
    try (var input = npm.loadResource(name)) {
      var resource =
          ResourceParser.parseJsonToResource(
              input, Objects.requireNonNullElse(npm.fhirVersion(), workerContext.getFHIRVersion()));
      if (!(resource instanceof CanonicalResource canonical) || !canonical.hasUrl()) {
        throw new InitializationException(
            "Cannot verify preloaded generated package " + generated.id().coordinates());
      }
      var url = canonical.getUrl();
      if (canonical.hasVersion()) {
        url += "|" + canonical.getVersion();
      }
      var existing =
          workerContext.fetchResource(Resource.class, url, VersionResolutionRules.defaultRule());
      if (existing == null || !existing.equalsDeep(canonical)) {
        throw new InitializationException(
            "Generated package "
                + generated.id().coordinates()
                + " conflicts with an engine built-in resource: "
                + url);
      }
    }
  }

  static @NonNull Map<StructureDefinition, Path> extractAndLoadResourcesInContext(
      @NonNull ValidationEngine validationEngine, @NonNull NpmPackage npmPackage)
      throws IOException {
    return extractAndLoadResourcesInContext(
        validationEngine.getContext(), npmPackage, Path.of(npmPackage.getPath()));
  }

  static @NonNull Map<StructureDefinition, Path> extractAndLoadResourcesInContext(
      @NonNull SimpleWorkerContext workerContext,
      @NonNull NpmPackage npmPackage,
      @NonNull Path packageSource)
      throws IOException {
    final var structureDefinitionsFromPackage = new HashMap<StructureDefinition, Path>();
    final Path packageFolder = packageSource.resolve(PACKAGE_FOLDER);
    if (!Files.isDirectory(packageFolder)) {
      return structureDefinitionsFromPackage;
    }
    final List<Path> resourceFiles;
    try (var entries = Files.list(packageFolder)) {
      resourceFiles =
          entries
              .filter(Files::isRegularFile)
              .filter(ContextPackageLoader::isPackageJsonResourceFile)
              .sorted(Comparator.comparing(path -> path.getFileName().toString()))
              .toList();
    }
    if (resourceFiles.isEmpty()) {
      return structureDefinitionsFromPackage;
    }
    final String fhirVersion = resolveFhirVersion(npmPackage, workerContext);
    for (var currentResourceFilePath : resourceFiles) {
      try (var inputStream =
          new BufferedInputStream(
              Files.newInputStream(currentResourceFilePath), STREAM_BUFFER_SIZE)) {
        final var parsedPackageResource =
            ResourceParser.parseJsonToResource(inputStream, fhirVersion);
        if (parsedPackageResource instanceof StructureDefinition sd) {
          structureDefinitionsFromPackage.put(sd, currentResourceFilePath);
        }
        // IMPORTANT: load resource in Context Cache
        workerContext.cacheResource(parsedPackageResource);
      } catch (Exception ignored) {
        log.warn("Skipping not parseable resource {}", currentResourceFilePath.getFileName());
      }
    }
    return structureDefinitionsFromPackage;
  }

  private static String resolveFhirVersion(
      NpmPackage npmPackage, SimpleWorkerContext workerContext) {
    try {
      return Objects.requireNonNullElse(npmPackage.fhirVersion(), workerContext.getFHIRVersion());
    } catch (Exception ignored) {
      return workerContext.getFHIRVersion();
    }
  }

  private static boolean isPackageJsonResourceFile(Path path) {
    final var fileName = path.getFileName().toString();
    return fileName.endsWith(".json")
        && !fileName.startsWith(".")
        && !PACKAGE_MANIFEST.equals(fileName);
  }

  static @NonNull String extractProfilePrefixFromStructureDefinition(
      Collection<StructureDefinition> structureDefinitionsFromPackage) {
    var referenceStructureDefinition =
        structureDefinitionsFromPackage.stream()
            .findFirst()
            .orElseThrow(() -> new SnapshotGenerationException("No StructureDefinition found"));
    log.debug("Parsed URL: {}", referenceStructureDefinition.getUrl());
    return getParent(referenceStructureDefinition.getUrl());
  }

  private static String getParent(String resourcePath) {
    return resourcePath.replaceAll("StructureDefinition/.*", "StructureDefinition/");
  }

  /** Loads a resolved package from an archive stream in memory, extracted directory, or cache. */
  private static NpmPackage loadAsNpmPackage(
      @NonNull ResolvedPackage fhirPackage,
      @Nullable FilesystemPackageCacheManager packageManager,
      @Nullable Map<ArchiveCacheKey, NpmPackage> archiveCache) {
    final String packageCoordinates = fhirPackage.id().coordinates();
    try {
      if (fhirPackage.isArchive()) {
        final var archivePath = fhirPackage.packagePath().toAbsolutePath().normalize();
        if (archiveCache != null) {
          final var key = ArchiveCacheKey.of(archivePath);
          final var cached = archiveCache.get(key);
          if (cached != null) {
            return cached;
          }
          final var loaded = loadFromArchive(archivePath, packageCoordinates);
          archiveCache.put(key, loaded);
          return loaded;
        }
        return loadFromArchive(archivePath, packageCoordinates);
      }
      // Load the package directly from directory, if it is an extracted package
      if (Files.exists(fhirPackage.packagePath().resolve(PACKAGE_FOLDER))) {
        return NpmPackage.fromFolder(fhirPackage.packagePath().toString(), false);
      }
      if (packageManager == null) {
        throw new PackageDownloadException(
            "The given package is not available locally, so it can't be loaded in context");
      }
      log.debug("Accessing the cache folder {}", packageManager.getFolder());
      final var npmPackage =
          packageManager.loadPackageFromCacheOnly(
              fhirPackage.id().name(), fhirPackage.id().version());
      if (Objects.isNull(npmPackage)) {
        throw new PackageDownloadException(
            "The given package is not available locally, so it can't be loaded in context");
      }

      return npmPackage;
    } catch (Exception e) {
      log.error(
          "Could not load the package: {} - cause: {}",
          packageCoordinates,
          e.getLocalizedMessage());
      log.debug(e.getMessage(), e);
      throw new PackageLoadFailedException("Failed to load " + packageCoordinates);
    }
  }

  private static NpmPackage loadFromArchive(Path archivePath, String packageCoordinates)
      throws IOException {
    try (var input =
        new BufferedInputStream(Files.newInputStream(archivePath), STREAM_BUFFER_SIZE)) {
      return NpmPackage.fromPackage(input, packageCoordinates);
    }
  }

  record ArchiveCacheKey(Path path, long size, long lastModifiedMillis) {
    static ArchiveCacheKey of(Path normalizedPath) throws IOException {
      return new ArchiveCacheKey(
          normalizedPath,
          Files.size(normalizedPath),
          Files.getLastModifiedTime(normalizedPath).toMillis());
    }
  }
}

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
import de.gematik.refv.lib.exceptions.RefValException;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.TerminologyConfiguration;
import de.gematik.refv.lib.package_resolver.entity.LocalArchive;
import de.gematik.refv.lib.package_resolver.entity.PackageId;
import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import org.fhir.ucum.UcumEssenceService;
import org.fhir.ucum.UcumException;
import org.hl7.fhir.convertors.txClient.TerminologyClientFactory;
import org.hl7.fhir.model.ModelContext;
import org.hl7.fhir.standalone.context.SimpleWorkerContext;
import org.hl7.fhir.utilities.FhirPublication;
import org.hl7.fhir.utilities.npm.CommonPackages;
import org.hl7.fhir.utilities.npm.FilesystemPackageCacheManager;
import org.hl7.fhir.utilities.npm.NpmPackage;
import org.hl7.fhir.utilities.settings.FhirSettings;
import org.hl7.fhir.validation.ValidatorUtils;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Factory creating lightweight {@link SimpleWorkerContext} instances for snapshot generation
 * without instantiating a full {@code ValidationEngine}.
 */
final class SnapshotWorkerContextFactory {
  private static final Logger log = LoggerFactory.getLogger(SnapshotWorkerContextFactory.class);
  private static final int STREAM_BUFFER_SIZE = 64 * 1024;
  private static final String USER_AGENT = "gematik/refvalidator";

  private SnapshotWorkerContextFactory() {}

  static WorkerContextSession createCoreContext(@NonNull ContextConfiguration contextConfiguration)
      throws RefValException {
    Objects.requireNonNull(contextConfiguration, "The context configuration must not be null");
    return createCoreContextInternal(contextConfiguration, null);
  }

  static WorkerContextSession createCoreContext(
      @NonNull ContextConfiguration contextConfiguration, @NonNull Path generatedCorePackage)
      throws RefValException {
    Objects.requireNonNull(contextConfiguration, "The context configuration must not be null");
    Objects.requireNonNull(generatedCorePackage, "The generated core package must not be null");
    return createCoreContextInternal(contextConfiguration, generatedCorePackage);
  }

  private static WorkerContextSession createCoreContextInternal(
      ContextConfiguration contextConfiguration, Path generatedCorePackage) {
    final var fhirRelease = contextConfiguration.fhirRelease();
    if (log.isInfoEnabled()) {
      log.info("Creating a new FHIR Snapshot Context for Version {}", fhirRelease.alias());
    }
    Path managedTerminologyCachePath = null;
    try {
      Path terminologyCachePath = contextConfiguration.terminology().cachePath();
      if (terminologyCachePath == null) {
        managedTerminologyCachePath = Files.createTempDirectory("refv-tx-");
        terminologyCachePath = managedTerminologyCachePath;
      }
      final var packageManager = createPackageCacheManager(contextConfiguration);
      final var coreNpm =
          generatedCorePackage != null
              ? loadCoreFromPath(generatedCorePackage, fhirRelease.corePackageId())
              : loadBundledOrCachedPackage(fhirRelease.corePackageId(), packageManager);
      final var workerContext =
          buildWorkerContext(coreNpm, contextConfiguration, terminologyCachePath, packageManager);
      return new WorkerContextSession(workerContext, packageManager, managedTerminologyCachePath);
    } catch (Exception e) {
      if (managedTerminologyCachePath != null) {
        ManagedTemporaryDirectory.owned(managedTerminologyCachePath).close();
      }
      throw new InitializationException(
          "Failed to create a new snapshot context: " + e.getMessage(), e);
    }
  }

  private static SimpleWorkerContext buildWorkerContext(
      NpmPackage coreNpm,
      ContextConfiguration contextConfiguration,
      Path terminologyCachePath,
      FilesystemPackageCacheManager packageManager)
      throws IOException, UcumException {
    final var modelContext = ModelContext.fullCoreContext();
    final var version =
        Objects.requireNonNullElse(
            coreNpm.fhirVersion(), contextConfiguration.fhirRelease().corePackageVersion());
    final var locale = parseLocale(contextConfiguration.locale());
    final var loggingService = new ThreadSafeSlf4jLoggingService(log);
    final var loader = ValidatorUtils.loaderForVersion(modelContext, version);
    final var context =
        new SimpleWorkerContext.SimpleWorkerContextBuilder(modelContext)
            .withTerminologyCachePath(terminologyCachePath.toString())
            .withUserAgent(USER_AGENT)
            .withLocale(locale)
            .withLoggingService(loggingService)
            .withAllowLoadingDuplicates(true)
            .fromPackage(coreNpm, loader, false);

    context.setProgress(false);
    context.setCanNoTS(true);
    context.setAllowLoadingDuplicates(true);
    context.setLocale(locale);
    context.setLogger(loggingService);
    loadUcumService(context);
    loadCrossVersionExtensions(context, packageManager);
    configureTerminologyServer(context, contextConfiguration, terminologyCachePath);
    return context;
  }

  private static void loadUcumService(SimpleWorkerContext context)
      throws IOException, UcumException {
    try (InputStream ucumStream =
        SnapshotWorkerContextFactory.class
            .getClassLoader()
            .getResourceAsStream("ucum-essence.xml")) {
      if (ucumStream != null) {
        context.setUcumService(new UcumEssenceService(ucumStream));
      }
    }
  }

  private static void loadCrossVersionExtensions(
      SimpleWorkerContext context, FilesystemPackageCacheManager packageManager)
      throws IOException {
    final String xverCoordinates =
        CommonPackages.ID_XVER + PackageId.PACKAGE_SEPARATOR + CommonPackages.VER_XVER;
    if (context.hasPackage(CommonPackages.ID_XVER, CommonPackages.VER_XVER)) {
      return;
    }
    final var xverNpm = loadBundledOrCachedPackage(xverCoordinates, packageManager);
    if (xverNpm != null) {
      context.loadFromPackage(xverNpm, null);
    }
  }

  private static void configureTerminologyServer(
      SimpleWorkerContext context,
      ContextConfiguration contextConfiguration,
      Path terminologyCachePath)
      throws IOException {
    final var terminologyConfiguration = contextConfiguration.terminology();
    context.initTxCache(terminologyCachePath.toString());
    context.setCachingAllowed(true);
    context.setCanRunWithoutTerminology(true);
    if (terminologyConfiguration
            .remoteLoadingPolicy()
            .equals(TerminologyConfiguration.RemoteLoadingPolicy.ALLOWED)
        && Objects.nonNull(terminologyConfiguration.serverUri())) {
      log.debug("Connecting to the terminology server {}", terminologyConfiguration.serverUri());
      context.setCanRunWithoutTerminology(false);
      final var publication =
          FhirPublication.fromCode(contextConfiguration.fhirRelease().corePackageVersion());
      final var txUrl = terminologyConfiguration.serverUri().toString();
      context.connectToTSServer(
          new TerminologyClientFactory(publication),
          txUrl,
          USER_AGENT,
          null,
          FhirSettings.getDefaultTxEcosystemFor(txUrl));
    } else {
      context.setNoTerminologyServer(true);
    }
  }

  private static FilesystemPackageCacheManager createPackageCacheManager(
      ContextConfiguration contextConfiguration) throws IOException {
    Files.createDirectories(contextConfiguration.packageLoading().cachePath());
    final var manager =
        new FilesystemPackageCacheManager.Builder()
            .withCacheFolder(contextConfiguration.packageLoading().cachePath().toString())
            .build();
    manager.setMinimalMemory(true);
    return manager;
  }

  private static NpmPackage loadCoreFromPath(Path generatedCorePackage, String coordinates)
      throws IOException {
    final var normalized = generatedCorePackage.toAbsolutePath().normalize();
    if (Files.isRegularFile(normalized)
        && normalized.getFileName().toString().endsWith(LocalArchive.ARCHIVE_PACKAGE_EXTENSION)) {
      try (var in = new BufferedInputStream(Files.newInputStream(normalized), STREAM_BUFFER_SIZE)) {
        return NpmPackage.fromPackage(in, coordinates);
      }
    }
    return NpmPackage.fromFolder(normalized.toString(), false);
  }

  static NpmPackage loadBundledOrCachedPackage(
      String coordinates, FilesystemPackageCacheManager packageManager) throws IOException {
    final String archiveFileName =
        coordinates.replace(PackageId.PACKAGE_SEPARATOR, LocalArchive.PACKAGE_SEPARATOR)
            + LocalArchive.ARCHIVE_PACKAGE_EXTENSION;
    try (InputStream bundled =
        FhirRelease.class.getResourceAsStream("/packages/" + archiveFileName)) {
      if (bundled != null) {
        try (var buffered = new BufferedInputStream(bundled, STREAM_BUFFER_SIZE)) {
          return NpmPackage.fromPackage(buffered, coordinates);
        }
      }
    }
    return packageManager.loadPackage(coordinates, null);
  }

  private static Locale parseLocale(String localeString) {
    if (localeString.contains("-")) {
      final var parts = localeString.split("-", 2);
      return Locale.of(parts[0], parts[1]);
    }
    return Locale.of(localeString);
  }

  record WorkerContextSession(
      SimpleWorkerContext context,
      FilesystemPackageCacheManager packageCacheManager,
      Path managedTerminologyCachePath) {}
}

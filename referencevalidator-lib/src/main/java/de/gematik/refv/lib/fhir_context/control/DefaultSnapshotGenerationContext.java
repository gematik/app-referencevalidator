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
import de.gematik.refv.lib.exceptions.SnapshotGenerationException;
import de.gematik.refv.lib.fhir_context.boundary.SnapshotGenerationContext;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.MessageId;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.package_resolver.entity.PackageId;
import de.gematik.refv.lib.package_resolver.entity.PackageResolution;
import de.gematik.refv.lib.package_resolver.entity.ResolvedPackage;
import de.gematik.refv.lib.snapshot.entity.SnapshotGenerationResult;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.hl7.fhir.model.core.StructureDefinition;
import org.hl7.fhir.standalone.context.ContextUtilities;
import org.hl7.fhir.standalone.context.SimpleWorkerContext;
import org.hl7.fhir.utilities.npm.FilesystemPackageCacheManager;
import org.hl7.fhir.utilities.npm.NpmPackage;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Initializes and clones lightweight {@link SimpleWorkerContext} instances for FHIR snapshot
 * generation.
 *
 * <p>Non-conflicting clones copy the context's resource index maps in memory without re-parsing
 * dependencies. When a generated core package archive replaces the base core package, the
 * bootstrapped core context is cached per archive fingerprint and cloned in memory for subsequent
 * packages, preserving strict dependency isolation.
 */
class DefaultSnapshotGenerationContext implements SnapshotGenerationContext {
  private static final Logger log = LoggerFactory.getLogger(DefaultSnapshotGenerationContext.class);
  private static final int MAX_CACHED_CORE_CONTEXTS = 2;

  private final ContextConfiguration contextConfiguration;
  private final SimpleWorkerContext workerContext;
  private final FilesystemPackageCacheManager packageCacheManager;
  private final ManagedTemporaryDirectory terminologyCacheLease;
  private final List<ResolvedPackage> loadedPackages;
  private final Map<ContextPackageLoader.ArchiveCacheKey, NpmPackage> archiveCache;
  private final Map<CoreReplacementKey, CachedCoreContext> coreBaseCache;
  private final boolean ownsCoreBaseCache;

  public DefaultSnapshotGenerationContext(@NonNull ContextConfiguration contextConfiguration)
      throws InitializationException {
    this(contextConfiguration, List.of(), List.of(), new ConcurrentHashMap<>());
  }

  public DefaultSnapshotGenerationContext(
      @NonNull ContextConfiguration contextConfiguration, @NonNull PackageResolution packagesToLoad)
      throws InitializationException {
    this(contextConfiguration, packagesToLoad.packages(), List.of(), new ConcurrentHashMap<>());
  }

  private DefaultSnapshotGenerationContext(
      ContextConfiguration contextConfiguration,
      Collection<ResolvedPackage> inherited,
      Collection<ResolvedPackage> generated,
      Map<ContextPackageLoader.ArchiveCacheKey, NpmPackage> archiveCache) {
    this.contextConfiguration = contextConfiguration;
    this.loadedPackages = mergePackages(inherited, generated);
    this.archiveCache = archiveCache;
    this.coreBaseCache = new LinkedHashMap<>();
    this.ownsCoreBaseCache = true;
    SimpleWorkerContext createdContext = null;
    FilesystemPackageCacheManager createdPackageManager = null;
    ManagedTemporaryDirectory createdLease = null;
    try {
      var coreCoordinates = contextConfiguration.fhirRelease().corePackageId();
      var generatedCore =
          generated.stream()
              .filter(pkg -> pkg.id().coordinates().equals(coreCoordinates))
              .findFirst();
      final var workerSession =
          generatedCore.isPresent()
              ? SnapshotWorkerContextFactory.createCoreContext(
                  contextConfiguration, generatedCore.orElseThrow().packagePath())
              : SnapshotWorkerContextFactory.createCoreContext(contextConfiguration);
      createdContext = workerSession.context();
      createdPackageManager = workerSession.packageCacheManager();
      createdLease =
          workerSession.managedTerminologyCachePath() == null
              ? null
              : ManagedTemporaryDirectory.owned(workerSession.managedTerminologyCachePath());
      var replacementIds = generated.stream().map(ResolvedPackage::id).toList();
      ContextPackageLoader.loadPackagesInContext(
          createdContext,
          inherited.stream().filter(pkg -> !replacementIds.contains(pkg.id())).toList(),
          createdPackageManager,
          archiveCache);
      ContextPackageLoader.loadGeneratedPackagesInContext(
          createdContext,
          generated.stream()
              .filter(pkg -> !pkg.id().coordinates().equals(coreCoordinates))
              .toList(),
          createdPackageManager,
          archiveCache);
    } catch (Exception e) {
      if (createdLease != null) {
        createdLease.close();
      }
      throw new InitializationException(e.getLocalizedMessage(), e);
    }
    this.workerContext = createdContext;
    this.packageCacheManager = createdPackageManager;
    this.terminologyCacheLease = createdLease;
  }

  /**
   * Returns the path to the cache where packages are stored.
   *
   * @return the path to the cache store
   */
  @Override
  public @NonNull Path cachePath() {
    return contextConfiguration.packageLoading().cachePath();
  }

  @Override
  public @NonNull FhirRelease fhirVersion() {
    return contextConfiguration.fhirRelease();
  }

  @Override
  public @NonNull SnapshotGenerationResult generateSnapshots(@NonNull Path packageSource)
      throws SnapshotGenerationException {
    NpmPackage npmPackage = null;
    try {
      // Load package manifest directly from directory without a redundant pre-generation index
      // rebuild; resources are enumerated from package/ and indexes are rebuilt once after write.
      npmPackage = NpmPackage.fromFolder(packageSource.toString(), false);
      final var structureDefinitionsFromPackage =
          ContextPackageLoader.extractAndLoadResourcesInContext(
              workerContext, npmPackage, packageSource);
      if (structureDefinitionsFromPackage.isEmpty()) {
        final String message =
            String.format(
                "No structure definitions found for package %s, skipping snapshot generation",
                npmPackage.name());
        log.info(message);
        return new SnapshotGenerationResult(
            List.of(
                ResultMessage.fromMessage(
                    IssueSeverity.WARNING, MessageId.NO_ERROR.getCode(), message)));
      }

      // Generate missing snapshots and persist updated definitions back to disk.
      final var newlyGenerated =
          generateSnapshots(workerContext, structureDefinitionsFromPackage.keySet());
      storeStructureDefinitionSnapshots(
          structureDefinitionsFromPackage,
          newlyGenerated,
          FhirRelease.ofVersion(
              Objects.requireNonNullElse(
                  npmPackage.fhirVersion(),
                  contextConfiguration.fhirRelease().corePackageVersion())));
      rebuildPackageIndexes(npmPackage, packageSource);

      return new SnapshotGenerationResult(
          List.of(
              ResultMessage.fromMessage(
                  IssueSeverity.INFORMATION,
                  MessageId.NO_ERROR.getCode(),
                  "Generation completed without issues for %s#%s"
                      .formatted(npmPackage.name(), npmPackage.version()))));

    } catch (Exception e) {
      log.error("Failed to generate snapshots: {}", e.getLocalizedMessage(), e);
      final String message;
      if (Objects.nonNull(npmPackage)) {
        message =
            "Failed to generate snapshots for %s#%s"
                .formatted(npmPackage.name(), npmPackage.version());
      } else {
        message = "Failed to generate snapshots for " + packageSource;
      }
      return new SnapshotGenerationResult(
          List.of(
              ResultMessage.fromMessage(
                  IssueSeverity.ERROR,
                  MessageId.SNAPSHOT_GENERATION_ERROR.getCode(),
                  message + ": " + e.getMessage())));
    }
  }

  static void rebuildPackageIndexes(NpmPackage npmPackage, Path packageSource) throws IOException {
    for (var folder : npmPackage.getFolders().values()) {
      folder.getTypes().clear();
    }
    npmPackage.buildIndexes(packageSource.toString());
  }

  @Override
  public @NonNull SnapshotGenerationContext cloneContext(
      @NonNull Collection<ResolvedPackage> resolvedPackages) {
    log.debug("Cloning an existing Context and loading custom dependencies");
    final var coreCoordinates = contextConfiguration.fhirRelease().corePackageId();
    ResolvedPackage replacedCore = null;
    boolean hasOtherReplacement = false;
    final var additionalPackages = new ArrayList<ResolvedPackage>(resolvedPackages.size());
    for (var pkg : resolvedPackages) {
      if (pkg.id().coordinates().equals(coreCoordinates)
          && workerContext.hasPackage(pkg.id().name(), pkg.id().version())) {
        replacedCore = pkg;
      } else if (workerContext.hasPackage(pkg.id().name(), pkg.id().version())) {
        hasOtherReplacement = true;
      } else {
        additionalPackages.add(pkg);
      }
    }

    if (replacedCore == null && !hasOtherReplacement) {
      return new DefaultSnapshotGenerationContext(this, resolvedPackages);
    }

    if (replacedCore != null && !hasOtherReplacement && replacedCore.isArchive()) {
      final var cachedBase = getOrCreateCachedCoreBase(replacedCore);
      return new DefaultSnapshotGenerationContext(
          cachedBase, contextConfiguration, additionalPackages, archiveCache);
    }

    return new DefaultSnapshotGenerationContext(
        contextConfiguration, loadedPackages, resolvedPackages, archiveCache);
  }

  private CachedCoreContext getOrCreateCachedCoreBase(ResolvedPackage replacedCore) {
    final var archivePath = replacedCore.packagePath().toAbsolutePath().normalize();
    final CoreReplacementKey key;
    try {
      key =
          new CoreReplacementKey(
              replacedCore.id(), ContextPackageLoader.ArchiveCacheKey.of(archivePath));
    } catch (IOException e) {
      throw new InitializationException(
          "Failed to inspect generated core package archive: " + archivePath, e);
    }

    synchronized (coreBaseCache) {
      final var existing = coreBaseCache.get(key);
      if (existing != null) {
        if (log.isDebugEnabled()) {
          log.debug("Reusing cached snapshot core context for {}", replacedCore.id().coordinates());
        }
        return existing;
      }
    }

    final var created = buildCachedCoreBase(replacedCore);
    CachedCoreContext evicted = null;
    synchronized (coreBaseCache) {
      final var existing = coreBaseCache.get(key);
      if (existing != null) {
        created.close();
        return existing;
      }
      if (coreBaseCache.size() >= MAX_CACHED_CORE_CONTEXTS) {
        var iterator = coreBaseCache.entrySet().iterator();
        evicted = iterator.next().getValue();
        iterator.remove();
      }
      coreBaseCache.put(key, created);
    }
    if (evicted != null) {
      evicted.close();
    }
    return created;
  }

  private CachedCoreContext buildCachedCoreBase(ResolvedPackage replacedCore) {
    ManagedTemporaryDirectory lease = null;
    try {
      final var session =
          SnapshotWorkerContextFactory.createCoreContext(
              contextConfiguration, replacedCore.packagePath());
      lease =
          session.managedTerminologyCachePath() == null
              ? null
              : ManagedTemporaryDirectory.owned(session.managedTerminologyCachePath());
      final var inheritedWithoutCore =
          loadedPackages.stream().filter(pkg -> !pkg.id().equals(replacedCore.id())).toList();
      ContextPackageLoader.loadPackagesInContext(
          session.context(), inheritedWithoutCore, session.packageCacheManager(), archiveCache);
      final var basePackages = mergePackages(inheritedWithoutCore, List.of(replacedCore));
      return new CachedCoreContext(
          session.context(), session.packageCacheManager(), lease, basePackages);
    } catch (Exception e) {
      if (lease != null) {
        lease.close();
      }
      throw new InitializationException(e.getLocalizedMessage(), e);
    }
  }

  private static List<ResolvedPackage> mergePackages(
      Collection<ResolvedPackage> inherited, Collection<ResolvedPackage> generated) {
    var merged = new LinkedHashMap<PackageId, ResolvedPackage>();
    for (var pkg : inherited) {
      merged.put(pkg.id(), pkg);
    }
    for (var pkg : generated) {
      merged.put(pkg.id(), pkg);
    }
    return List.copyOf(merged.values());
  }

  @Override
  public void close() {
    if (ownsCoreBaseCache) {
      final List<CachedCoreContext> toClose;
      synchronized (coreBaseCache) {
        toClose = List.copyOf(coreBaseCache.values());
        coreBaseCache.clear();
      }
      toClose.forEach(CachedCoreContext::close);
    }
    if (terminologyCacheLease != null) {
      terminologyCacheLease.close();
    }
  }

  /**
   * Initializes internally a new FHIR context by cloning a previously initialized {@link
   * SimpleWorkerContext} and loading the supplied {@link ResolvedPackage} dependencies.
   */
  private DefaultSnapshotGenerationContext(
      @NonNull DefaultSnapshotGenerationContext other,
      @NonNull Collection<ResolvedPackage> packages)
      throws InitializationException {
    Objects.requireNonNull(other, "A valid context must be supplied");
    Objects.requireNonNull(packages, "A list of packages must be supplied");
    this.contextConfiguration = other.contextConfiguration;
    this.loadedPackages = mergePackages(other.loadedPackages, packages);
    this.packageCacheManager = other.packageCacheManager;
    this.archiveCache = other.archiveCache;
    this.coreBaseCache = other.coreBaseCache;
    this.ownsCoreBaseCache = false;
    ManagedTemporaryDirectory retainedLease = null;
    try {
      this.workerContext = new SimpleWorkerContext(other.workerContext);
      retainedLease =
          other.terminologyCacheLease == null ? null : other.terminologyCacheLease.retain();
      log.trace(
          "Source Snapshot Generation Context: {}", System.identityHashCode(other.workerContext));
      log.trace("New Snapshot Generation Context: {}", System.identityHashCode(this.workerContext));
      ContextPackageLoader.loadPackagesInContext(
          this.workerContext, packages, this.packageCacheManager, this.archiveCache);
    } catch (Exception e) {
      if (retainedLease != null) {
        retainedLease.close();
      }
      throw new InitializationException(
          "Failed to create a new custom Snapshot Generation Context: " + e.getLocalizedMessage(),
          e);
    }
    this.terminologyCacheLease = retainedLease;
  }

  private DefaultSnapshotGenerationContext(
      CachedCoreContext cachedBase,
      ContextConfiguration contextConfiguration,
      Collection<ResolvedPackage> additionalPackages,
      Map<ContextPackageLoader.ArchiveCacheKey, NpmPackage> archiveCache) {
    this.contextConfiguration = contextConfiguration;
    this.loadedPackages = mergePackages(cachedBase.loadedPackages(), additionalPackages);
    this.packageCacheManager = cachedBase.packageCacheManager();
    this.archiveCache = archiveCache;
    this.coreBaseCache = Map.of();
    this.ownsCoreBaseCache = false;
    ManagedTemporaryDirectory retainedLease = null;
    try {
      this.workerContext = new SimpleWorkerContext(cachedBase.workerContext());
      retainedLease =
          cachedBase.terminologyCacheLease() == null
              ? null
              : cachedBase.terminologyCacheLease().retain();
      ContextPackageLoader.loadPackagesInContext(
          this.workerContext, additionalPackages, this.packageCacheManager, this.archiveCache);
    } catch (Exception e) {
      if (retainedLease != null) {
        retainedLease.close();
      }
      throw new InitializationException(
          "Failed to create a new custom Snapshot Generation Context: " + e.getLocalizedMessage(),
          e);
    }
    this.terminologyCacheLease = retainedLease;
  }

  /**
   * Generates Snapshots for the given collection of {@link StructureDefinition}, using the given
   * context. Returns the set of definitions for which a new snapshot was generated.
   */
  private Set<StructureDefinition> generateSnapshots(
      @NonNull SimpleWorkerContext workerContext,
      Collection<StructureDefinition> structureDefinitions)
      throws SnapshotGenerationException {
    final var contextUtilities = new ContextUtilities(workerContext);
    final Set<StructureDefinition> generated = Collections.newSetFromMap(new IdentityHashMap<>());

    try {
      for (var sdFromPackage : structureDefinitions) {
        log.debug(
            "Processing {}|{} object={}",
            sdFromPackage.getUrl(),
            sdFromPackage.getVersion(),
            System.identityHashCode(sdFromPackage));
        if (generateSnapshotIfNeeded(contextUtilities, workerContext, sdFromPackage)) {
          generated.add(sdFromPackage);
        }
      }
      return generated;
    } catch (Exception e) {
      throw new SnapshotGenerationException(e.getLocalizedMessage(), e);
    }
  }

  private boolean generateSnapshotIfNeeded(
      ContextUtilities contextUtilities,
      SimpleWorkerContext workerContext,
      StructureDefinition structureDefinition) {
    boolean hasSnapshot =
        structureDefinition.hasSnapshot() && structureDefinition.getSnapshot().hasElement();
    boolean generated = false;
    if (structureDefinition.hasBaseDefinition() && !hasSnapshot) {
      log.debug(
          "Generating snapshot for {}|{} object={}",
          structureDefinition.getUrl(),
          structureDefinition.getVersion(),
          System.identityHashCode(structureDefinition));
      contextUtilities.generateSnapshot(structureDefinition);
      generated = true;
    }
    workerContext.cacheResource(structureDefinition);
    return generated;
  }

  void storeStructureDefinitionSnapshots(
      Map<StructureDefinition, Path> structureDefinitionsFromPackage, FhirRelease release)
      throws IOException {
    storeStructureDefinitionSnapshots(
        structureDefinitionsFromPackage, structureDefinitionsFromPackage.keySet(), release);
  }

  private void storeStructureDefinitionSnapshots(
      Map<StructureDefinition, Path> structureDefinitionsFromPackage,
      Set<StructureDefinition> definitionsToWrite,
      FhirRelease release)
      throws IOException {
    for (var entry : structureDefinitionsFromPackage.entrySet()) {
      var sd = entry.getKey();
      // Check that StructureDefinition has a snapshot now
      if (sd.hasSnapshot() && sd.getSnapshot().hasElement()) {
        log.debug("StructureDefinition '{}' has been generated correctly", sd.getName());
      } else {
        log.warn("StructureDefinition '{}' does not contain a snapshot", sd.getName());
      }

      if (definitionsToWrite.contains(sd)) {
        Files.write(
            entry.getValue(),
            ResourceParser.composeForRelease(sd, release),
            StandardOpenOption.TRUNCATE_EXISTING);
      }
    }
  }

  private record CoreReplacementKey(
      PackageId id, ContextPackageLoader.ArchiveCacheKey archiveKey) {}

  private record CachedCoreContext(
      SimpleWorkerContext workerContext,
      FilesystemPackageCacheManager packageCacheManager,
      ManagedTemporaryDirectory terminologyCacheLease,
      List<ResolvedPackage> loadedPackages) {
    void close() {
      if (terminologyCacheLease != null) {
        terminologyCacheLease.close();
      }
    }
  }
}

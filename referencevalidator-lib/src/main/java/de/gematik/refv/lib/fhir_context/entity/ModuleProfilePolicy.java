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
package de.gematik.refv.lib.fhir_context.entity;

import de.gematik.refv.lib.validation.entity.ProfileCanonical;
import de.gematik.refv.valmodule.api.entity.ProfileDefinition;
import de.gematik.refv.valmodule.api.entity.ProfileFamily;
import de.gematik.refv.valmodule.api.entity.ProfileVersion;
import de.gematik.refv.valmodule.api.entity.ValidationModuleManifest;
import java.math.BigInteger;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

/** Module profile support and unknown-profile behavior projected into validation policy. */
public record ModuleProfilePolicy(
    boolean errorOnUnknownProfile, @NonNull List<ProfileFamilySupport> profileFamilies) {

  private static final String PATCH_VERSION_REGEX = "\\d+\\.\\d+\\.\\d+";

  public ModuleProfilePolicy {
    profileFamilies = List.copyOf(Objects.requireNonNull(profileFamilies));
  }

  /**
   * Projects only profile support and unknown-profile behavior from the module manifest.
   *
   * @param manifest loaded module manifest
   * @return immutable profile policy for validation contexts
   */
  public static @NonNull ModuleProfilePolicy fromManifest(
      @NonNull ValidationModuleManifest manifest) {
    Objects.requireNonNull(manifest);
    return new ModuleProfilePolicy(
        manifest.errorOnUnknownProfile(),
        manifest.profileFamilies().values().stream().map(ModuleProfilePolicy::supportOf).toList());
  }

  /**
   * Returns whether the module supports the canonical and version, including short patch aliases.
   */
  public boolean supports(@NonNull ProfileCanonical profile) {
    return resolveProfileVersion(profile).isPresent();
  }

  /**
   * Resolves a canonical using the profile-family versions declared by the module. An explicit
   * patch version is retained when a declared minor version is used for package routing. A
   * versionless canonical uses its explicit default, sole version, or highest numeric semantic
   * version.
   *
   * @param profile canonical and requested version
   * @return the same canonical with its resolved version, or empty when unsupported
   */
  public @NonNull Optional<ProfileCanonical> resolveProfileVersion(
      @NonNull ProfileCanonical profile) {
    return resolveProfileVersion(profile, null);
  }

  /**
   * Resolves a canonical, optionally requiring its selected definition to be loaded in a context.
   * An explicit patch version must be present exactly. If a versionless canonical's configured
   * default is unavailable for that profile, the highest loaded semantic version declared by its
   * family is selected.
   *
   * @param profile canonical and requested version
   * @param loadedVersions available versions, or null to use all module-declared versions
   * @return the same canonical with its resolved version, or empty when unsupported or unavailable
   */
  public @NonNull Optional<ProfileCanonical> resolveProfileVersion(
      @NonNull ProfileCanonical profile, @Nullable Collection<String> loadedVersions) {
    Objects.requireNonNull(profile);
    var profileUrl = profile.canonical().toString();
    ProfileFamilySupport prefixFallback = null;
    for (var family : profileFamilies) {
      if (!profileUrl.startsWith(family.urlPrefix())) {
        continue;
      }
      if (prefixFallback == null) {
        prefixFallback = family;
      }
      var profileName = profileUrl.substring(family.urlPrefix().length());
      if (family.profiles().contains(profileName)) {
        return family
            .resolveVersion(profile.version(), loadedVersions)
            .map(version -> new ProfileCanonical(profile.canonical(), version));
      }
    }
    return prefixFallback == null
        ? Optional.empty()
        : prefixFallback
            .resolveVersion(profile.version(), loadedVersions)
            .map(version -> new ProfileCanonical(profile.canonical(), version));
  }

  /** Resolves a canonical to its manifest version key for package-group selection. */
  public @NonNull Optional<ProfileCanonical> resolveRoutingVersion(
      @NonNull ProfileCanonical profile) {
    Objects.requireNonNull(profile);
    var family = matchingFamily(profile.canonical().toString());
    return family
        .flatMap(value -> value.resolveRoutingVersion(profile.version()))
        .map(version -> new ProfileCanonical(profile.canonical(), version));
  }

  /** Returns a profile's configured FHIRPath date source, if it has one. */
  public @NonNull Optional<String> validityDateSource(@NonNull ProfileCanonical profile) {
    Objects.requireNonNull(profile);
    var family = matchingFamily(profile.canonical().toString());
    if (family.isEmpty()) {
      return Optional.empty();
    }
    var value = family.get();
    var profileName = value.profileName(profile.canonical().toString());
    if (profileName.isEmpty()) {
      return Optional.empty();
    }
    var routingVersion = value.resolveRoutingVersion(profile.version());
    if (routingVersion.isEmpty()) {
      return Optional.empty();
    }
    return Optional.ofNullable(value.profileDefinitions().get(profileName.get()))
        .flatMap(definition -> definition.dateSourceFor(routingVersion.get()));
  }

  /**
   * Selects the package-group name declared for a profile and date. A missing date uses that
   * version's open-ended group.
   */
  public @NonNull Optional<String> packageGroupFor(
      @NonNull ProfileCanonical profile, @Nullable LocalDate referenceDate) {
    Objects.requireNonNull(profile);
    var family = matchingFamily(profile.canonical().toString());
    if (family.isEmpty()) {
      return Optional.empty();
    }
    var routingVersion = family.get().resolveRoutingVersion(profile.version());
    if (routingVersion.isEmpty()) {
      return Optional.empty();
    }
    var profileVersion = family.get().versionDefinitions().get(routingVersion.get());
    if (profileVersion == null) {
      return Optional.empty();
    }
    return referenceDate == null
        ? profileVersion.openEndedPeriod().map(period -> period.packageGroupName())
        : profileVersion.periodFor(referenceDate).map(period -> period.packageGroupName());
  }

  private Optional<ProfileFamilySupport> matchingFamily(String profileUrl) {
    ProfileFamilySupport prefixFallback = null;
    for (var family : profileFamilies) {
      if (!profileUrl.startsWith(family.urlPrefix())) {
        continue;
      }
      if (prefixFallback == null) {
        prefixFallback = family;
      }
      if (family.profileName(profileUrl).filter(family.profiles()::contains).isPresent()) {
        return Optional.of(family);
      }
    }
    return Optional.ofNullable(prefixFallback);
  }

  /**
   * Resolves a requested version against versions available to the caller. An exact match wins. If
   * the request is numeric {@code X.Y}, the highest numeric {@code X.Y.Z} candidate is returned;
   * other abbreviated or non-numeric versions are not expanded.
   *
   * @param requestedVersion requested version, possibly abbreviated as {@code X.Y}
   * @param availableVersions full or exact versions available for resolution
   * @return the exact or resolved version, or empty when no candidate matches
   */
  public static @NonNull Optional<String> resolveLoadedVersion(
      @Nullable String requestedVersion, @NonNull Collection<String> availableVersions) {
    Objects.requireNonNull(availableVersions);
    if (requestedVersion == null || requestedVersion.isBlank()) {
      return Optional.empty();
    }
    if (availableVersions.contains(requestedVersion)) {
      return Optional.of(requestedVersion);
    }
    if (!requestedVersion.matches("\\d+\\.\\d+")) {
      return Optional.empty();
    }
    var majorMinorPrefix = requestedVersion + ".";
    return availableVersions.stream()
        .filter(version -> version.startsWith(majorMinorPrefix))
        .filter(version -> version.matches(PATCH_VERSION_REGEX))
        .max(ModuleProfilePolicy::comparePatchVersions);
  }

  /** Compares the three numeric components of already-validated patch versions. */
  private static int comparePatchVersions(String left, String right) {
    var leftParts = left.split("\\.");
    var rightParts = right.split("\\.");
    for (var index = 0; index < leftParts.length; index++) {
      var comparison =
          new BigInteger(leftParts[index]).compareTo(new BigInteger(rightParts[index]));
      if (comparison != 0) {
        return comparison;
      }
    }
    return 0;
  }

  /** Compares numeric semantic versions with missing patch components treated as zero. */
  public static int compareSemanticVersions(String left, String right) {
    var leftParts = left.split("\\.");
    var rightParts = right.split("\\.");
    var componentCount = Math.max(leftParts.length, rightParts.length);
    for (var index = 0; index < componentCount; index++) {
      var leftComponent = index < leftParts.length ? leftParts[index] : "0";
      var rightComponent = index < rightParts.length ? rightParts[index] : "0";
      var comparison = new BigInteger(leftComponent).compareTo(new BigInteger(rightComponent));
      if (comparison != 0) {
        return comparison;
      }
    }
    return Integer.compare(leftParts.length, rightParts.length);
  }

  /** Copies the profile lookup data needed from one manifest family. */
  private static ProfileFamilySupport supportOf(ProfileFamily family) {
    var versions = Objects.requireNonNull(family.versions());
    var profiles = Objects.requireNonNull(family.profiles());
    return new ProfileFamilySupport(
        family.canonicalBase(),
        family.defaultVersion(),
        versions.keySet(),
        profiles.keySet(),
        versions,
        profiles);
  }

  public record ProfileFamilySupport(
      @NonNull String canonicalBase,
      @Nullable String defaultVersion,
      @NonNull Set<String> versions,
      @NonNull Set<String> profiles,
      @NonNull Map<String, ProfileVersion> versionDefinitions,
      @NonNull Map<String, ProfileDefinition> profileDefinitions) {

    public ProfileFamilySupport(
        String canonicalBase, String defaultVersion, Set<String> versions, Set<String> profiles) {
      this(canonicalBase, defaultVersion, versions, profiles, Map.of(), Map.of());
    }

    public ProfileFamilySupport {
      Objects.requireNonNull(canonicalBase);
      versions = Set.copyOf(Objects.requireNonNull(versions));
      profiles = Set.copyOf(Objects.requireNonNull(profiles));
      versionDefinitions = Map.copyOf(Objects.requireNonNull(versionDefinitions));
      profileDefinitions = Map.copyOf(Objects.requireNonNull(profileDefinitions));
    }

    /** Normalizes this family's canonical base for profile-name matching with a trailing slash. */
    private String urlPrefix() {
      return canonicalBase.endsWith("/") ? canonicalBase : canonicalBase + "/";
    }

    private Optional<String> profileName(String profileUrl) {
      return profileUrl.startsWith(urlPrefix())
          ? Optional.of(profileUrl.substring(urlPrefix().length()))
          : Optional.empty();
    }

    private Optional<String> resolveRoutingVersion(@Nullable String requestedVersion) {
      if (requestedVersion == null || requestedVersion.isBlank()) {
        if (defaultVersion != null && versions.contains(defaultVersion)) {
          return Optional.of(defaultVersion);
        }
        if (versions.size() == 1) {
          return versions.stream().findFirst();
        }
        return latestSemanticVersion(versions);
      }
      if (versions.contains(requestedVersion)) {
        return Optional.of(requestedVersion);
      }
      if (requestedVersion.matches(PATCH_VERSION_REGEX)) {
        var minor = minorVersion(requestedVersion).orElseThrow();
        if (versions.contains(minor)) {
          return Optional.of(minor);
        }
      }
      return resolveLoadedVersion(requestedVersion, versions);
    }

    /**
     * Resolves an exact version, family default, or highest matching patch in the available set.
     */
    private Optional<String> resolveVersion(
        @Nullable String profileVersion, @Nullable Collection<String> loadedVersions) {
      var routingVersion = resolveRoutingVersion(profileVersion);
      if (routingVersion.isEmpty()) {
        return Optional.empty();
      }
      if (loadedVersions == null) {
        if (profileVersion != null
            && profileVersion.matches(PATCH_VERSION_REGEX)
            && minorVersion(profileVersion).filter(routingVersion.get()::equals).isPresent()) {
          return Optional.of(profileVersion);
        }
        return Optional.of(routingVersion.get());
      }
      var availableVersions = availableLoadedVersions(loadedVersions);
      if (profileVersion != null && profileVersion.matches(PATCH_VERSION_REGEX)) {
        return availableVersions.contains(profileVersion)
            ? Optional.of(profileVersion)
            : Optional.empty();
      }
      if (profileVersion == null || profileVersion.isBlank()) {
        var resolvedDefault =
            ModuleProfilePolicy.resolveLoadedVersion(routingVersion.get(), availableVersions);
        if (resolvedDefault.isPresent()) {
          return resolvedDefault;
        }
        var sameMinorVersion =
            ModuleProfilePolicy.resolveLoadedVersion(
                minorVersionString(routingVersion.get()), availableVersions);
        return sameMinorVersion.isPresent()
            ? sameMinorVersion
            : latestSemanticVersion(availableVersions);
      }
      return ModuleProfilePolicy.resolveLoadedVersion(profileVersion, availableVersions);
    }

    private List<String> availableLoadedVersions(Collection<String> loadedVersions) {
      return loadedVersions.stream()
          .filter(version -> versions.contains(version) || isLoadedPatchOfDeclaredMinor(version))
          .distinct()
          .toList();
    }

    private boolean isLoadedPatchOfDeclaredMinor(String version) {
      if (!version.matches(PATCH_VERSION_REGEX)) {
        return false;
      }
      return versions.contains(version.substring(0, version.lastIndexOf('.')));
    }

    private Optional<String> minorVersion(String version) {
      if (version.matches(PATCH_VERSION_REGEX)) {
        return Optional.of(version.substring(0, version.lastIndexOf('.')));
      }
      if (version.matches("\\d+\\.\\d+")) {
        return Optional.of(version);
      }
      return Optional.empty();
    }

    private static String minorVersionString(String version) {
      var parts = version.split("\\.");
      return parts[0] + "." + parts[1];
    }

    private Optional<String> latestSemanticVersion(Collection<String> candidates) {
      return candidates.stream()
          .filter(version -> version.matches("\\d+\\.\\d+(\\.\\d+)?"))
          .max(ModuleProfilePolicy::compareSemanticVersions);
    }
  }
}

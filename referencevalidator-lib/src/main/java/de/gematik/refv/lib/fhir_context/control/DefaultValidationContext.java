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

import ca.uhn.fhir.model.api.TemporalPrecisionEnum;
import de.gematik.refv.lib.exceptions.InitializationException;
import de.gematik.refv.lib.exceptions.ValidationException;
import de.gematik.refv.lib.fhir_context.boundary.ValidationContext;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.MessageId;
import de.gematik.refv.lib.fhir_context.entity.ModuleProfilePolicy;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.fhir_context.entity.ValidationPolicyConfiguration;
import de.gematik.refv.lib.package_resolver.entity.ResolvedPackage;
import de.gematik.refv.lib.validation.entity.FhirResource;
import de.gematik.refv.lib.validation.entity.JsonFhirResource;
import de.gematik.refv.lib.validation.entity.ProfileCanonical;
import de.gematik.refv.lib.validation.entity.ValidationResult;
import java.io.IOException;
import java.io.InputStream;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import org.hl7.fhir.model.Base;
import org.hl7.fhir.model.Base.CopyObjectOptions;
import org.hl7.fhir.model.core.BaseDateTimeType;
import org.hl7.fhir.model.core.OperationOutcome;
import org.hl7.fhir.model.core.StructureDefinition;
import org.hl7.fhir.model.core.VersionResolutionRules;
import org.hl7.fhir.model.utilities.EOperationOutcome;
import org.hl7.fhir.model.utilities.formats.FhirFormat;
import org.hl7.fhir.services.elementmodel.Element;
import org.hl7.fhir.services.fhirpath.FHIRPathEngine;
import org.hl7.fhir.utilities.i18n.I18nConstants;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.validation.ValidationEngine;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * This class is responsible for initializing the FHIR Context used for validation. Internally it
 * holds a {@link ValidationEngine} instance, which is the core of the HL7 Validation Library. The
 * ValidationEngine manages internally dependencies and resources, so they can be used directly. The
 * clone of an existing ValidationEngine is not deep, instead it attempts to reusing previously
 * loaded dependencies, so the initialization is sped up.
 */
class DefaultValidationContext implements ValidationContext {

  private static final Logger log = LoggerFactory.getLogger(DefaultValidationContext.class);
  private static final String SOURCE_MSG = "source.msg";
  private static final ZoneId EUROPE_BERLIN = ZoneId.of("Europe/Berlin");
  private final ContextConfiguration contextConfiguration;
  private final ValidationEngine validationEngine;
  private final ManagedTemporaryDirectory terminologyCacheLease;
  private FHIRPathEngine contextFhirPathEngine;

  public DefaultValidationContext(
      @NonNull ContextConfiguration contextConfiguration,
      @NonNull Collection<ResolvedPackage> packagesToLoad)
      throws InitializationException {
    Objects.requireNonNull(contextConfiguration, "A valid context configuration must be supplied");
    Objects.requireNonNull(packagesToLoad, "A list of packages to load must be supplied");
    this.contextConfiguration = contextConfiguration;
    try {
      final var engineSession = ValidationEngineFactory.createNewCoreEngine(contextConfiguration);
      this.validationEngine = engineSession.engine();
      this.terminologyCacheLease =
          engineSession.managedTerminologyCachePath() == null
              ? null
              : ManagedTemporaryDirectory.owned(engineSession.managedTerminologyCachePath());
      ContextPackageLoader.loadPackagesInContext(this.validationEngine, packagesToLoad);
    } catch (Exception e) {
      close();
      throw new InitializationException("Failed to initialize validation context", e);
    }
  }

  @Override
  public @NonNull FhirRelease fhirVersion() {
    return contextConfiguration.fhirRelease();
  }

  /**
   * Performs the validation of a resource within the context, against a collection of profiles
   * provided by user.
   *
   * <p>The call to this method should be done only after loading the NPM Packages with additional
   * information, if the provided profiles are different from FHIR basic ones.
   *
   * @param fhirResource the FHIR resource to be validated
   * @param profiles a list of {@link ProfileCanonical} to validate against. If empty, it falls back
   *     to validate core HL7 FHIR structures
   * @return a {@link ResultMessage} containing the information about the validation status of the
   *     resource
   * @throws ValidationException in case of internal failures
   */
  @Override
  public @NonNull ValidationResult validate(
      @NonNull FhirResource fhirResource, @NonNull Collection<ProfileCanonical> profiles)
      throws ValidationException {
    return validate(fhirResource, profiles, null);
  }

  @Override
  public @NonNull ValidationResult validate(
      @NonNull FhirResource fhirResource,
      @NonNull Collection<ProfileCanonical> profiles,
      String selectedPackageGroup)
      throws ValidationException {
    try {
      var moduleProfilePolicy = contextConfiguration.validationPolicy().moduleProfilePolicy();
      var recursiveValidationAllowed =
          moduleProfilePolicy != null
              || contextConfiguration.validationPolicy().recursiveModePolicy()
                  == ValidationPolicyConfiguration.RecursiveModePolicy.ALLOWED;
      var profilesToCheck = new LinkedHashSet<>(profiles);
      Element parsedResource = null;
      if (moduleProfilePolicy != null || recursiveValidationAllowed) {
        parsedResource = parseResourceElement(fhirResource);
        profilesToCheck.addAll(
            profilesInResource(
                parsedResource, recursiveValidationAllowed, moduleProfilePolicy != null));
      }
      var unsupportedProfiles =
          assertProfilesAreLoadedInContext(profilesToCheck, moduleProfilePolicy);
      if (parsedResource != null && moduleProfilePolicy != null && selectedPackageGroup != null) {
        assertEmbeddedPackageGroupsMatchParent(
            parsedResource, selectedPackageGroup, moduleProfilePolicy);
      }
      var profilesAvailableForValidation =
          profiles.stream().filter(profile -> !unsupportedProfiles.contains(profile)).toList();
      final OperationOutcome operationOutcome;
      if (fhirResource instanceof JsonFhirResource jsonFhirResource) {
        operationOutcome =
            validateInEngine(
                FhirFormat.JSON,
                jsonFhirResource.inputStream(),
                profilesAvailableForValidation.stream().map(ProfileCanonical::value).toList(),
                recursiveValidationAllowed);
      } else {
        operationOutcome =
            validateInEngine(
                FhirFormat.XML,
                fhirResource.inputStream(),
                profilesAvailableForValidation.stream().map(ProfileCanonical::value).toList(),
                recursiveValidationAllowed);
      }
      // BUG HL7: the resources are still searched, even if the configuration is disabled
      final var fixedOutcome =
          suppressExternalAllowedContent(operationOutcome, contextConfiguration);
      return addUnsupportedProfileWarnings(
          OutcomeConverter.toValidationResult(fixedOutcome), unsupportedProfiles);
    } catch (Exception e) {
      throw new ValidationException(e.getLocalizedMessage(), e);
    }
  }

  private OperationOutcome validateInEngine(
      FhirFormat format,
      InputStream input,
      List<String> profiles,
      boolean recursiveValidationAllowed)
      throws IOException, EOperationOutcome {
    try (input) {
      return recursiveValidationAllowed
          ? RecursiveResourceValidation.validate(validationEngine, format, input, profiles)
          : validationEngine.validate(format, input, profiles);
    }
  }

  /**
   * Extracts root and/or embedded {@code meta.profile} canonicals before engine validation.
   *
   * @param resource resource to inspect
   * @param includeEmbedded whether Bundle or Parameters child resources are included
   * @param includeRoot whether the root resource's profiles are included
   * @return distinct profiles in encounter order
   */
  private Element parseResourceElement(FhirResource resource) throws IOException {
    var format = resource instanceof JsonFhirResource ? FhirFormat.JSON : FhirFormat.XML;
    try (var input = resource.inputStream()) {
      return org.hl7.fhir.services.elementmodel.Manager.parseSingle(
          validationEngine.getContext(), input, format);
    }
  }

  private List<ProfileCanonical> profilesInResource(
      Element root, boolean includeEmbedded, boolean includeRoot) {
    var profiles = new LinkedHashSet<ProfileCanonical>();
    if (includeRoot) {
      profiles.addAll(EmbeddedResourceExtractor.profiles(root));
    }
    if (includeEmbedded) {
      EmbeddedResourceExtractor.extract(root).stream()
          .map(EmbeddedResourceExtractor.EmbeddedResource::profiles)
          .forEach(profiles::addAll);
    }
    return List.copyOf(profiles);
  }

  private void assertEmbeddedPackageGroupsMatchParent(
      Element root, String parentPackageGroup, ModuleProfilePolicy moduleProfilePolicy) {
    var fhirPathEngine = resolveFhirPathEngine();
    for (var embeddedResource : EmbeddedResourceExtractor.extract(root)) {
      for (var profile : embeddedResource.profiles()) {
        var dateSource = moduleProfilePolicy.validityDateSource(profile);
        if (dateSource.isEmpty()) {
          continue;
        }
        var date =
            findValidityDate(embeddedResource.resource(), dateSource.get(), fhirPathEngine)
                .orElse(null);
        var embeddedPackageGroup = moduleProfilePolicy.packageGroupFor(profile, date);
        if (embeddedPackageGroup.isEmpty()) {
          throw new ValidationException(
              "Embedded profile '%s' at %s has no package group for date %s"
                  .formatted(profile.value(), embeddedResource.path(), date));
        }
        if (!parentPackageGroup.equals(embeddedPackageGroup.get())) {
          throw new ValidationException(
              ("Embedded profile '%s' at %s requires package group '%s', but the parent resource "
                      + "uses package group '%s'")
                  .formatted(
                      profile.value(),
                      embeddedResource.path(),
                      embeddedPackageGroup.get(),
                      parentPackageGroup));
        }
      }
    }
  }

  private Optional<LocalDate> findValidityDate(
      Element resource, String expression, FHIRPathEngine fhirPathEngine) {
    try {
      var values = fhirPathEngine.evaluate(resource, expression);
      if (values.size() != 1) {
        return Optional.empty();
      }
      return localDateFromValue(values.getFirst());
    } catch (Exception e) {
      throw new ValidationException(
          "Failed to evaluate embedded profile validity expression '%s'".formatted(expression), e);
    }
  }

  private Optional<LocalDate> localDateFromValue(Base value) {
    if (value instanceof BaseDateTimeType dateTime) {
      return localDateFromDateTime(dateTime);
    }
    if (value instanceof Element primitive) {
      return localDateFromPrimitive(primitive);
    }
    return Optional.empty();
  }

  private Optional<LocalDate> localDateFromDateTime(BaseDateTimeType dateTime) {
    if (dateTime.getPrecision() == TemporalPrecisionEnum.YEAR
        || dateTime.getPrecision() == TemporalPrecisionEnum.MONTH
        || dateTime.getValue() == null) {
      return Optional.empty();
    }
    var value = dateTime.getValue();
    if (dateTime.getTimeZone() == null) {
      return Optional.of(
          LocalDate.of(dateTime.getYear(), dateTime.getMonth() + 1, dateTime.getDay()));
    }
    return Optional.of(LocalDate.ofInstant(value.toInstant(), EUROPE_BERLIN));
  }

  private Optional<LocalDate> localDateFromPrimitive(Element primitive) {
    var value = primitive.getValue();
    if (value == null) {
      return Optional.empty();
    }
    return switch (primitive.fhirType()) {
      case "date" -> parseDate(value);
      case "dateTime" -> parseDateTimePrimitive(value);
      case "instant" -> parseDateTimeValue(value);
      default -> Optional.empty();
    };
  }

  private Optional<LocalDate> parseDateTimePrimitive(String value) {
    var date = parseDate(value);
    return date.isPresent() ? date : parseDateTimeValue(value);
  }

  private Optional<LocalDate> parseDate(String value) {
    try {
      return Optional.of(LocalDate.parse(value));
    } catch (DateTimeParseException ignored) {
      return Optional.empty();
    }
  }

  private Optional<LocalDate> parseDateTimeValue(String value) {
    var offsetDate = parseOffsetDateTime(value);
    return offsetDate.isPresent() ? offsetDate : parseLocalDateTime(value);
  }

  private Optional<LocalDate> parseOffsetDateTime(String value) {
    try {
      return Optional.of(
          LocalDate.ofInstant(OffsetDateTime.parse(value).toInstant(), EUROPE_BERLIN));
    } catch (DateTimeException ignored) {
      return Optional.empty();
    }
  }

  private Optional<LocalDate> parseLocalDateTime(String value) {
    try {
      return Optional.of(LocalDateTime.parse(value).toLocalDate());
    } catch (DateTimeException ignored) {
      return Optional.empty();
    }
  }

  /**
   * Requires supported profiles to be loaded and returns profiles allowed to continue with warning.
   */
  private List<ProfileCanonical> assertProfilesAreLoadedInContext(
      Collection<ProfileCanonical> profiles, ModuleProfilePolicy moduleProfilePolicy) {
    return profiles.stream()
        .map(profile -> checkProfileAvailability(profile, moduleProfilePolicy))
        .flatMap(Optional::stream)
        .toList();
  }

  /** Resolves one profile against available context definitions and the optional module policy. */
  private Optional<ProfileCanonical> checkProfileAvailability(
      ProfileCanonical profile, ModuleProfilePolicy moduleProfilePolicy) {
    var loadedVersions = loadedProfileVersions(profile);
    var resolvedProfile = resolveLoadedProfileVersion(profile, loadedVersions, moduleProfilePolicy);
    if (resolvedProfile.isEmpty()) {
      return unsupportedOrUnavailableProfile(profile, moduleProfilePolicy);
    }

    var resolved = resolvedProfile.get();
    ensureProfileIsLoaded(resolved);
    cacheProfileAlias(profile, resolved);
    return Optional.empty();
  }

  /** Applies strict failure or warning behavior when a profile cannot be resolved. */
  private Optional<ProfileCanonical> unsupportedOrUnavailableProfile(
      ProfileCanonical profile, ModuleProfilePolicy moduleProfilePolicy) {
    if (moduleProfilePolicy == null) {
      throw profileNotAvailable(profile);
    }
    if (moduleProfilePolicy.errorOnUnknownProfile()) {
      throw new ValidationException(
          "The profile is not supported by the validation module: " + profile.value());
    }
    return Optional.of(profile);
  }

  /** Fails when the context lacks the exact resolved StructureDefinition version. */
  private void ensureProfileIsLoaded(ProfileCanonical profile) {
    var version = profile.version().isBlank() ? null : profile.version();
    if (!validationEngine
        .getContext()
        .hasResourceVersion(StructureDefinition.class, profile.canonical().toString(), version)) {
      throw profileNotAvailable(profile);
    }
  }

  private FHIRPathEngine resolveFhirPathEngine() {
    if (contextFhirPathEngine == null) {
      contextFhirPathEngine = new FHIRPathEngine(validationEngine.getContext());
    }
    return contextFhirPathEngine;
  }

  /** Returns versions of definitions with the requested canonical URL loaded in this context. */
  private List<String> loadedProfileVersions(ProfileCanonical profile) {
    return validationEngine
        .getContext()
        .fetchResourceVersions(StructureDefinition.class, profile.canonical().toString())
        .stream()
        .filter(StructureDefinition::hasVersion)
        .map(StructureDefinition::getVersion)
        .distinct()
        .toList();
  }

  /** Resolves a canonical using only definitions currently loaded in this context. */
  private Optional<ProfileCanonical> resolveLoadedProfileVersion(
      ProfileCanonical profile,
      Collection<String> loadedVersions,
      ModuleProfilePolicy moduleProfilePolicy) {
    if (!profile.version().isBlank()) {
      if (loadedVersions.contains(profile.version())) {
        return Optional.of(profile);
      }
      return ModuleProfilePolicy.resolveLoadedVersion(profile.version(), loadedVersions)
          .filter(version -> profile.version().matches("\\d+\\.\\d+"))
          .map(version -> new ProfileCanonical(profile.canonical(), version));
    }
    if (validationEngine
        .getContext()
        .hasResourceVersion(StructureDefinition.class, profile.canonical().toString(), null)) {
      return Optional.of(profile);
    }
    if (moduleProfilePolicy != null) {
      var moduleResolved = moduleProfilePolicy.resolveProfileVersion(profile, loadedVersions);
      if (moduleResolved.isPresent()) {
        return moduleResolved;
      }
      if (moduleProfilePolicy.resolveRoutingVersion(profile).isPresent()) {
        return Optional.empty();
      }
    }
    return loadedVersions.stream()
        .filter(version -> version.matches("\\d+\\.\\d+(\\.\\d+)?"))
        .max(ModuleProfilePolicy::compareSemanticVersions)
        .map(version -> new ProfileCanonical(profile.canonical(), version));
  }

  /**
   * Adds a deep-copied version alias to this isolated context without mutating the source profile.
   */
  private void cacheProfileAlias(ProfileCanonical requested, ProfileCanonical resolved) {
    var context = validationEngine.getContext();
    if (context.hasResourceVersion(
        StructureDefinition.class, requested.canonical().toString(), requested.version())) {
      return;
    }
    StructureDefinition loadedDefinition =
        context.fetchResource(
            StructureDefinition.class, resolved.value(), VersionResolutionRules.defaultRule());
    if (loadedDefinition == null) {
      throw profileNotAvailable(resolved);
    }
    var alias = loadedDefinition.copy(EnumSet.noneOf(CopyObjectOptions.class));
    alias.setVersion(requested.version());
    context.cacheResource(alias);
  }

  /** Creates the stable validation failure used when a required profile is unavailable. */
  private static ValidationException profileNotAvailable(ProfileCanonical profile) {
    return new ValidationException(
        "The profile '%s' is not available in the FHIR context".formatted(profile.value()));
  }

  /** Adds explicit warnings for profiles that continue without module-specific validation. */
  private ValidationResult addUnsupportedProfileWarnings(
      ValidationResult result, Collection<ProfileCanonical> unsupportedProfiles) {
    if (unsupportedProfiles.isEmpty()) {
      return result;
    }
    var messages = new ArrayList<>(result.messages());
    unsupportedProfiles.stream()
        .map(profile ->
            ResultMessage.fromMessage(
                IssueSeverity.WARNING,
                MessageId.UNSUPPORTED_PROFILE.getCode(),
                "Profile '%s' is not supported by the module; no module profile validation was applied"
                    .formatted(profile.value())))
        .forEach(messages::add);
    messages.sort(ResultMessage.comparatorBySeverity());
    return new ValidationResult(messages);
  }

  @Override
  public @NonNull ValidationContext cloneContext(
      @NonNull Collection<ResolvedPackage> resolvedPackages) {
    log.debug("Cloning an existing Context and loading custom dependencies");
    return new DefaultValidationContext(this, resolvedPackages);
  }

  void prepareForConcurrentCloning() {
    validationEngine.prepare();
  }

  @Override
  public void close() {
    if (terminologyCacheLease != null) {
      terminologyCacheLease.close();
    }
  }

  /**
   * Initializes internally a new FHIR context with the one of a previously initialized FHIR Context
   * and additionally with the supplied {@link ResolvedPackage} content. Packages are not resolved
   * recursively.
   *
   * @param other the source FHIR Context to use
   * @param packages a list of {@link ResolvedPackage} to be imported
   * @throws InitializationException in case of initialization errors
   */
  private DefaultValidationContext(
      @NonNull DefaultValidationContext other, @NonNull Collection<ResolvedPackage> packages)
      throws InitializationException {
    Objects.requireNonNull(other, "A valid context must be supplied");
    Objects.requireNonNull(packages, "A list of packages must be supplied");
    try {
      this.contextConfiguration = other.contextConfiguration;
      this.validationEngine = new ValidationEngine(other.validationEngine);
      this.terminologyCacheLease =
          other.terminologyCacheLease == null ? null : other.terminologyCacheLease.retain();
      log.trace(
          "Source Snapshot Generation Context: {}",
          System.identityHashCode(other.validationEngine));
      log.trace(
          "New Snapshot Generation Context: {}", System.identityHashCode(this.validationEngine));
      ContextPackageLoader.loadPackagesInContext(this.validationEngine, packages);
    } catch (Exception e) {
      close();
      throw new InitializationException(
          "Failed to clone validation context with additional packages", e);
    }
  }

  private static OperationOutcome suppressExternalAllowedContent(
      OperationOutcome operationOutcome, ContextConfiguration contextConfiguration) {
    List<OperationOutcome.OperationOutcomeIssueComponent> outputComponents = new ArrayList<>();
    for (var issue : operationOutcome.getIssueList()) {
      // skip the issue containing the error
      if (shouldMessageBeIgnored(issue, contextConfiguration)) {
        continue;
      }

      outputComponents.add(issue);
    }

    return new OperationOutcome().setIssueList(outputComponents);
  }

  private static boolean shouldMessageBeIgnored(
      OperationOutcome.OperationOutcomeIssueComponent issue,
      @NonNull ContextConfiguration contextConfiguration) {
    if (!issue.hasUserData(SOURCE_MSG)
        || !(issue.getUserData(SOURCE_MSG) instanceof ValidationMessage validationMessage)
        || Objects.isNull(validationMessage.getMessageId())) {
      return false;
    }

    String messageId = validationMessage.getMessageId();

    if (ValidationPolicyConfiguration.AnyExtensionPolicy.ALLOWED.equals(
            contextConfiguration.validationPolicy().anyExtensionPolicy())
        && I18nConstants.EXTENSION_EXT_UNKNOWN_NOTHERE.contentEquals(messageId)) {
      return true;
    }

    if (ValidationPolicyConfiguration.ExampleRestReferencesPolicy.ALLOWED.equals(
            contextConfiguration.validationPolicy().exampleRestReferencesPolicy())
        && (I18nConstants.REFERENCE_REF_CANTRESOLVE.contentEquals(messageId)
            || I18nConstants.TYPE_SPECIFIC_CHECKS_DT_URL_RESOLVE.contains(messageId)
            || I18nConstants.BUNDLE_ENTRY_URL_MATCHES_TYPE_ID.contains(messageId))) {
      return true;
    }
    log.debug("Got Message Id {} with level: {}", messageId, validationMessage.getLevel());
    return false;
  }
}

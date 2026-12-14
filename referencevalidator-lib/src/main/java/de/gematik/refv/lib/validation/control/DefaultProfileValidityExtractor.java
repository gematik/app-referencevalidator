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
package de.gematik.refv.lib.validation.control;

import ca.uhn.fhir.model.api.TemporalPrecisionEnum;
import de.gematik.refv.lib.exceptions.InitializationException;
import de.gematik.refv.lib.exceptions.MissingProfileDefinitionException;
import de.gematik.refv.lib.exceptions.ParsingException;
import de.gematik.refv.lib.exceptions.ProfileMismatchException;
import de.gematik.refv.lib.exceptions.UnsupportedProfileException;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.ProfileValidity;
import de.gematik.refv.lib.fhir_context.entity.R4Version;
import de.gematik.refv.lib.fhir_context.entity.R5Version;
import de.gematik.refv.lib.fhir_context.entity.ValidationModuleIndex;
import de.gematik.refv.lib.validation.boundary.ProfileValidityExtractor;
import de.gematik.refv.lib.validation.entity.FhirResource;
import de.gematik.refv.lib.validation.entity.JsonFhirResource;
import de.gematik.refv.lib.validation.entity.ProfileCanonical;
import de.gematik.refv.lib.validation.entity.ValidationOptions;
import java.io.IOException;
import java.io.InputStream;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Date;
import java.util.Objects;
import java.util.Optional;
import java.util.TimeZone;
import java.util.regex.Pattern;
import org.hl7.fhir.instance.model.api.IAnyResource;
import org.hl7.fhir.model.ModelContext;
import org.hl7.fhir.model.core.BaseDateTimeType;
import org.hl7.fhir.model.core.Resource;
import org.hl7.fhir.services.fhirpath.FHIRPathEngine;
import org.hl7.fhir.standalone.context.SimpleWorkerContext;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Extracts the relevant Profile Canonical and Validity Date from a FHIR Resource, */
public class DefaultProfileValidityExtractor implements ProfileValidityExtractor {

  private static final Logger log = LoggerFactory.getLogger(DefaultProfileValidityExtractor.class);

  private final FHIRPathEngine fhirPathEngine;
  private final org.hl7.fhir.r4.fhirpath.FHIRPathEngine r4FhirPathEngine;

  /**
   * Default constructor. Internally creates a new {@link FHIRPathEngine} instance to be used for
   * search.
   */
  public DefaultProfileValidityExtractor() {
    this.fhirPathEngine = createFhirPathEngine();
    this.r4FhirPathEngine = createR4FhirPathEngine();
  }

  /**
   * Extracts the main Profile Canonical and the validity period of the Profile from the FHIR
   * Resource being analyzed and returns it in form of a {@link ProfileValidity} structure, matched
   * with the ones declared in the validation module.
   *
   * <p>Internally, it parses the FHIR Resource and extracts the main (first) Canonical encountered
   * in the resource. It checks that the Validation Module supports the Profile and returns the
   * associated validity period.
   *
   * @param fhirResource the {@link FhirResource} instance to analyze
   * @param fhirRelease the {@link FhirRelease} associated with the resource
   * @return an instance of {@link ProfileValidity}
   * @throws ParsingException in case of issues during the parsing of the resource
   */
  @Override
  public @NonNull ProfileValidity extractProfileValidity(
      @NonNull FhirResource fhirResource,
      @NonNull FhirRelease fhirRelease,
      @NonNull ValidationOptions validationOptions,
      @NonNull ValidationModuleIndex validationModuleIndex)
      throws ParsingException {
    Objects.requireNonNull(fhirResource, "The FHIR Resource cannot be null");
    Objects.requireNonNull(fhirRelease, "The FHIR Version cannot be null");
    Objects.requireNonNull(validationOptions, "The Validation Options cannot be null");
    Objects.requireNonNull(validationModuleIndex, "The Module Index cannot be null");
    try {
      final IAnyResource resource = parseResource(fhirResource, fhirRelease);
      var profileInResource = extractProfileFromResource(resource);
      if (profileInResource.isEmpty()) {
        throw new MissingProfileDefinitionException(
            "FHIR resources without a referenced profile are currently unsupported. Please provide"
                + " a profile parameter or a profile in the resource meta.profile element.");
      }

      var profileForValidation =
          getProfileForValidation(
              ProfileCanonical.fromCanonical(profileInResource.get()),
              validationOptions,
              validationModuleIndex);

      // extract and pass Date information
      var profileDateDefinition =
          findDateInResourceByConfiguredLocator(
              resource, profileForValidation, validationModuleIndex);
      return new ProfileValidity(profileForValidation, profileDateDefinition);
    } catch (Exception e) {
      var details = e.getLocalizedMessage();
      if (details == null || details.isBlank()) {
        details = e.getClass().getSimpleName();
      }
      throw new ParsingException(
          "Failed to parse or resolve the FHIR resource profile: " + details, e);
    }
  }

  private @NonNull Optional<String> extractProfileFromResource(
      @NonNull IAnyResource parsedResource) {
    var hasProfile =
        switch (parsedResource) {
          case org.hl7.fhir.r4.model.Resource r4 -> r4.hasMeta() && r4.getMeta().hasProfile();
          case Resource current -> current.hasMeta() && current.getMeta().hasProfile();
          default -> throw new IllegalArgumentException("Unsupported FHIR resource model");
        };
    if (hasProfile) {
      var profiles = parsedResource.getMeta().getProfile();
      if (profiles.size() > 1) {
        throw new UnsupportedProfileException("Multiple Profiles detected for resource");
      }
      var profile = profiles.getFirst();
      log.debug("Found profile: {}", profile.getValue());
      return Optional.of(profile.getValue());
    }
    log.debug("No profiles detected from resource");
    return Optional.empty();
  }

  private boolean hasNoMatchingProfile(
      @NonNull ProfileCanonical profileInResource, @NonNull Pattern profileFilterRegex) {
    log.debug(
        "Checking if the referenced profile in the resource matches the profile filter: {}...",
        profileFilterRegex);
    return !profileFilterRegex.matcher(profileInResource.toString()).find();
  }

  private IAnyResource parseResource(
      @NonNull FhirResource fhirResource, @NonNull FhirRelease fhirRelease) throws IOException {
    try (var input = fhirResource.inputStream()) {
      return switch (fhirRelease) {
        case R4Version ignored ->
            fhirResource instanceof JsonFhirResource
                ? new org.hl7.fhir.r4.formats.JsonParser().parse(input)
                : new org.hl7.fhir.r4.formats.XmlParser().parse(input);
        case R5Version r5 ->
            fhirResource instanceof JsonFhirResource
                ? parseJsonToResource(input, r5.alias())
                : parseXmlToResource(input, r5.alias());
      };
    }
  }

  private @NonNull ProfileCanonical getProfileForValidation(
      @NonNull ProfileCanonical profileInResource,
      @NonNull ValidationOptions validationOptions,
      @NonNull ValidationModuleIndex validationModuleIndex) {

    var profileFilterRegex = validationOptions.profileFilterRegex();
    // Verify first that the Profile Filter Regular Expression matches against any of the declared
    // resources
    if (profileFilterRegex != null && hasNoMatchingProfile(profileInResource, profileFilterRegex)) {
      throw new ProfileMismatchException(
          String.format(
              "The referenced profiles in the resource does not match the profile filter: %s."
                  + " Referenced profile: %s",
              profileFilterRegex, profileInResource));
    }

    if (Objects.nonNull(validationOptions.profileToValidate())) {
      log.warn(
          "Profile for validation has been passed by user: {}",
          validationOptions.profileToValidate());
      return resolveProfileForValidation(
          validationOptions.profileToValidate(), validationModuleIndex);
    }

    return resolveProfileForValidation(profileInResource, validationModuleIndex);
  }

  /**
   * Resolves the selected profile against the module policy, retaining unsupported canonicals only
   * when the module configures warning behavior.
   */
  private @NonNull ProfileCanonical resolveProfileForValidation(
      ProfileCanonical profile, ValidationModuleIndex validationModuleIndex) {
    var resolvedProfile = validationModuleIndex.resolveProfileVersion(profile);
    if (resolvedProfile.isPresent()) {
      return resolvedProfile.get();
    }
    if (validationModuleIndex.errorOnUnknownProfile()) {
      if (log.isDebugEnabled()) {
        log.debug(
            "Profile {} has no module package mapping; deferring availability checks to the FHIR"
                + " context",
            profile.value());
      }
      return profile;
    }
    if (log.isWarnEnabled()) {
      log.warn(
          "Profile {} is not supported by the module; continuing without module profile validation",
          profile.value());
    }
    return profile;
  }

  private Optional<LocalDate> findDateInResourceByConfiguredLocator(
      @NonNull IAnyResource resource,
      @NonNull ProfileCanonical fhirProfile,
      @NonNull ValidationModuleIndex validationModuleIndex) {
    var dateSource =
        validationModuleIndex.getValidityDateSource(
            fhirProfile.canonical().toString(), fhirProfile.version());
    if (dateSource.isPresent()) {
      log.debug("Validity date source detected: {}", dateSource.get());
      return findCreationDate(resource, dateSource.get());
    }

    return Optional.empty();
  }

  /**
   * Scans a {@link Resource} for a given FHIR Expression to extract a LocalDate field.
   *
   * <p>Timezone-bearing values are converted to Europe/Berlin; values without a timezone retain
   * their calendar date.
   *
   * @param resource a valid parsed FHIR resource
   * @param expression a FHIR expression to be used for extracting the LocalDate field.
   * @return an Optional object with the found LocalDate, if present
   */
  private Optional<LocalDate> findCreationDate(
      @NonNull IAnyResource resource, @NonNull String expression) {
    if (expression.isBlank()) {
      throw new IllegalArgumentException(
          "Invalid arguments provided for the evaluation of date validity");
    }
    try {
      var foundPaths =
          switch (resource) {
            case org.hl7.fhir.r4.model.Resource r4 -> r4FhirPathEngine.evaluate(r4, expression);
            case Resource current -> fhirPathEngine.evaluate(current, expression);
            default -> throw new IllegalArgumentException("Unsupported FHIR resource model");
          };
      if (foundPaths == null || foundPaths.size() != 1) {
        return Optional.empty();
      }
      return switch (foundPaths.getFirst()) {
        case org.hl7.fhir.r4.model.BaseDateTimeType date ->
            toLocalDate(
                date.getPrecision(),
                date.getValue(),
                date.getTimeZone(),
                date.getYear(),
                date.getMonth(),
                date.getDay());
        case BaseDateTimeType date ->
            toLocalDate(
                date.getPrecision(),
                date.getValue(),
                date.getTimeZone(),
                date.getYear(),
                date.getMonth(),
                date.getDay());
        default -> Optional.empty();
      };
    } catch (Exception e) {
      log.debug(
          "Could not extract a usable validity date using expression '{}', continuing without a"
              + " date",
          expression,
          e);
      return Optional.empty();
    }
  }

  private Optional<LocalDate> toLocalDate(
      TemporalPrecisionEnum precision,
      Date value,
      TimeZone timeZone,
      Integer year,
      Integer month,
      Integer day) {
    if (precision == TemporalPrecisionEnum.YEAR
        || precision == TemporalPrecisionEnum.MONTH
        || value == null) {
      return Optional.empty();
    }
    return Optional.of(
        timeZone == null
            ? LocalDate.of(year, month + 1, day)
            : LocalDate.ofInstant(value.toInstant(), ZoneId.of("Europe/Berlin")));
  }

  /**
   * Parses the input stream according to the FHIR Version specified in the {@link
   * ContextConfiguration} configuration.
   *
   * @param inputStream the stream containing the FHIR content to be parsed
   * @param fhirVersion version of FHIR to use for parsing
   * @return an instance of {@link Resource}
   * @throws IOException in case of I/O Errors
   */
  static Resource parseJsonToResource(@NonNull InputStream inputStream, @NonNull String fhirVersion)
      throws IOException {
    return ProfileResourceParser.parseJsonToResource(inputStream, fhirVersion);
  }

  /**
   * Parses the input stream according to the FHIR Version specified in the {@link
   * ContextConfiguration} configuration.
   *
   * @param inputStream the stream containing the FHIR content to be parsed
   * @param fhirVersion version of FHIR to use for parsing
   * @return an instance of {@link Resource}
   * @throws IOException in case of I/O Errors
   */
  static Resource parseXmlToResource(@NonNull InputStream inputStream, @NonNull String fhirVersion)
      throws IOException {
    return ProfileResourceParser.parseXmlToResource(inputStream, fhirVersion);
  }

  /** Creates a fresh {@link FHIRPathEngine} with a blank {@link SimpleWorkerContext}. */
  private FHIRPathEngine createFhirPathEngine() {
    try {
      var context =
          new SimpleWorkerContext.SimpleWorkerContextBuilder(ModelContext.minimalContext())
              .fromNothing();
      return new FHIRPathEngine(context);
    } catch (IOException e) {
      throw new InitializationException("Failed to create FHIRPathEngine", e);
    }
  }

  @SuppressWarnings("removal")
  private org.hl7.fhir.r4.fhirpath.FHIRPathEngine createR4FhirPathEngine() {
    try {
      return new org.hl7.fhir.r4.fhirpath.FHIRPathEngine(
          org.hl7.fhir.r4.context.SimpleWorkerContext.fromNothing());
    } catch (IOException e) {
      throw new InitializationException("Failed to create R4 FHIRPathEngine", e);
    }
  }
}

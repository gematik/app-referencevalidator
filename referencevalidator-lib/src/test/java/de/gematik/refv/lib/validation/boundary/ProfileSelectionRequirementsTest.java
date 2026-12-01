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
package de.gematik.refv.lib.validation.boundary;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import de.gematik.refv.lib.exceptions.MissingProfileDefinitionException;
import de.gematik.refv.lib.exceptions.ParsingException;
import de.gematik.refv.lib.exceptions.ProfileMismatchException;
import de.gematik.refv.lib.exceptions.ProfileOutsideValidityPeriodException;
import de.gematik.refv.lib.exceptions.UnsupportedProfileException;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.ValidationModuleIndex;
import de.gematik.refv.lib.validation.control.DefaultProfileValidityExtractor;
import de.gematik.refv.lib.validation.entity.FhirResource;
import de.gematik.refv.lib.validation.entity.ProfileCanonical;
import de.gematik.refv.lib.validation.entity.ValidationOptions;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Appender;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

class ProfileSelectionRequirementsTest {
  static final String PROFILE = "http://example.org/Patient";
  static final String OVERRIDE = "http://example.org/Override";

  @ParameterizedTest(name = "{0}")
  @MethodSource("profileCases")
  void extractsSupportedProfiles(String requirement) {
    var extractor = ProfileValidityExtractor.defaultExtractor();
    var index = index(null);
    var release = FhirRelease.asR4();
    var options = ValidationOptions.defaultConfiguration();
    var patient = patient("");
    switch (requirement) {
      case "R3.1" -> {
        for (var resource :
            List.of(
                patient,
                FhirResource.fromXml(
                    "<Patient xmlns=\"http://hl7.org/fhir\"><meta><profile value=\""
                        + PROFILE
                        + "|1.0\"/></meta></Patient>"))) {
          assertEquals(
              ProfileCanonical.fromCanonical(PROFILE + "|1.0"),
              extractor
                  .extractProfileValidity(resource, release, options, index)
                  .profileCanonical());
        }
      }
      case "R3.2" ->
          assertEquals(
              ProfileCanonical.fromCanonical(PROFILE + "|1.0"),
              extractor
                  .extractProfileValidity(patient, release, options, index)
                  .profileCanonical());
      case "R3.3" -> {
        for (var type : List.of("Bundle", "Parameters")) {
          var field = type.equals("Bundle") ? "entry" : "parameter";
          var rootProfiled =
              FhirResource.fromJson(
                  "{\"resourceType\":\""
                      + type
                      + "\",\"meta\":{\"profile\":[\""
                      + PROFILE
                      + "|1.0\"]},\""
                      + field
                      + "\":[{\"resource\":{\"resourceType\":\"Patient\",\"meta\":{\"profile\":[\""
                      + OVERRIDE
                      + "|2.0\"]}}}]}");
          assertEquals(
              ProfileCanonical.fromCanonical(PROFILE + "|1.0"),
              extractor
                  .extractProfileValidity(rootProfiled, release, options, index)
                  .profileCanonical());
          var childOnlyProfiled =
              FhirResource.fromJson(
                  "{\"resourceType\":\""
                      + type
                      + "\",\""
                      + field
                      + "\":[{\"resource\":{\"resourceType\":\"Patient\",\"meta\":{\"profile\":[\""
                      + PROFILE
                      + "|1.0\"]}}}]}");
          assertInstanceOf(
              MissingProfileDefinitionException.class,
              assertThrows(
                      ParsingException.class,
                      () ->
                          extractor.extractProfileValidity(
                              childOnlyProfiled, release, options, index))
                  .getCause());
        }
      }
      case "R3.4" -> {
        var missing = FhirResource.fromJson("{\"resourceType\":\"Patient\"}");
        var override = options(OVERRIDE + "|2.0", null);
        assertInstanceOf(
            MissingProfileDefinitionException.class,
            assertThrows(
                    ParsingException.class,
                    () -> extractor.extractProfileValidity(missing, release, override, index))
                .getCause());
      }
      case "R3.5" -> {
        var multiple =
            FhirResource.fromJson(
                "{\"resourceType\":\"Patient\",\"meta\":{\"profile\":[\""
                    + PROFILE
                    + "\",\""
                    + OVERRIDE
                    + "\"]}}");
        assertInstanceOf(
            UnsupportedProfileException.class,
            assertThrows(
                    ParsingException.class,
                    () -> extractor.extractProfileValidity(multiple, release, options, index))
                .getCause());
      }
      case "R3.6" -> {
        var filtered = options(OVERRIDE + "|2.0", Pattern.compile("does-not-match"));
        assertInstanceOf(
            ProfileMismatchException.class,
            assertThrows(
                    ParsingException.class,
                    () -> extractor.extractProfileValidity(patient, release, filtered, index))
                .getCause());
        verify(index, never()).resolveProfileVersion(any(ProfileCanonical.class));
      }
      case "R3.7" -> {
        var override = options(OVERRIDE + "|2.0", Pattern.compile("example"));
        assertEquals(
            ProfileCanonical.fromCanonical(OVERRIDE + "|2.0"),
            extractor.extractProfileValidity(patient, release, override, index).profileCanonical());
      }
      case "R3.8" -> {
        when(index.resolveProfileVersion(ProfileCanonical.fromCanonical(PROFILE + "|1.0")))
            .thenReturn(Optional.empty());
        assertEquals(
            ProfileCanonical.fromCanonical(PROFILE + "|1.0"),
            extractor.extractProfileValidity(patient, release, options, index).profileCanonical());
        when(index.resolveProfileVersion(ProfileCanonical.fromCanonical(OVERRIDE)))
            .thenReturn(Optional.empty());
        var override = options(OVERRIDE, null);
        assertEquals(
            ProfileCanonical.fromCanonical(OVERRIDE),
            extractor.extractProfileValidity(patient, release, override, index).profileCanonical());
      }
      case "R3.9" -> {
        var malformed = FhirResource.fromJson("{not JSON");
        assertNotNull(
            assertThrows(
                    ParsingException.class,
                    () -> extractor.extractProfileValidity(malformed, release, options, index))
                .getCause());
      }
      case "R3.10" -> {
        assertThrows(
            NullPointerException.class,
            () -> extractor.extractProfileValidity(null, release, options, index));
        assertThrows(
            NullPointerException.class,
            () -> extractor.extractProfileValidity(patient, null, options, index));
        assertThrows(
            NullPointerException.class,
            () -> extractor.extractProfileValidity(patient, release, null, index));
        assertThrows(
            NullPointerException.class,
            () -> extractor.extractProfileValidity(patient, release, options, null));
      }
      case "R3.11" -> {
        var profile = ProfileCanonical.fromCanonical(PROFILE + "|1.0");
        when(index.resolveProfileVersion(profile)).thenReturn(Optional.empty());
        when(index.errorOnUnknownProfile()).thenReturn(false);

        var diagnostics = new ArrayList<String>();
        var appender = mock(Appender.class);
        when(appender.getName()).thenReturn("validation-profile-requirement");
        when(appender.isStarted()).thenReturn(true);
        doAnswer(
                invocation -> {
                  diagnostics.add(
                      invocation.getArgument(0, LogEvent.class).getMessage().getFormattedMessage());
                  return null;
                })
            .when(appender)
            .append(any());

        var logger = (Logger) LogManager.getLogger(DefaultProfileValidityExtractor.class);
        var previousLevel = logger.getLevel();
        logger.setLevel(Level.WARN);
        logger.addAppender(appender);
        try {
          assertEquals(
              profile,
              extractor
                  .extractProfileValidity(patient, release, options, index)
                  .profileCanonical());
          assertTrue(
              diagnostics.stream()
                  .anyMatch(
                      message -> message.contains("continuing without module profile validation")));
        } finally {
          logger.removeAppender(appender);
          logger.setLevel(previousLevel);
        }
      }
      default -> fail("Unexpected requirement " + requirement);
    }
  }

  static Stream<String> profileCases() {
    return Stream.of(
        "R3.1", "R3.2", "R3.3", "R3.4", "R3.5", "R3.6", "R3.7", "R3.8", "R3.9", "R3.10", "R3.11");
  }

  @DisplayName("R3.12 Resolves a short profile version to the highest declared patch")
  @Test
  void shortProfileVersionResolvesToHighestPatch() {
    var index = index(null);
    var shortProfile = ProfileCanonical.fromCanonical(PROFILE + "|1.0");
    var resolvedProfile = ProfileCanonical.fromCanonical(PROFILE + "|1.0.3");
    when(index.resolveProfileVersion(shortProfile)).thenReturn(Optional.of(resolvedProfile));

    assertEquals(
        resolvedProfile,
        ProfileValidityExtractor.defaultExtractor()
            .extractProfileValidity(
                patient(""), FhirRelease.asR4(), ValidationOptions.defaultConfiguration(), index)
            .profileCanonical());
    verify(index).getValidityDateSource(PROFILE, "1.0.3");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("dateCases")
  void extractsValidityDates(String requirement) {
    switch (requirement) {
      case "R4.1" -> {
        var index = index("Patient.birthDate");
        assertEquals(
            Optional.of(LocalDate.of(2025, 1, 2)),
            extract(patient(",\"birthDate\":\"2025-01-02\""), index).validityDate());
        verify(index).getValidityDateSource(PROFILE, "1.0");
      }
      case "R4.2" -> {
        for (var release : List.of(FhirRelease.asR4(), FhirRelease.asR5())) {
          for (var resource : patientsWithBirthDate(null)) {
            assertTrue(extract(resource, index(null), release).validityDate().isEmpty());
            for (var expression :
                List.of(
                    "Patient.birthDate",
                    "???",
                    "(@2025-01-01 | @2025-01-02)",
                    "'not a date'",
                    "true",
                    "1")) {
              var result = extract(resource, index(expression), release);
              assertEquals(
                  ProfileCanonical.fromCanonical(PROFILE + "|1.0"), result.profileCanonical());
              assertTrue(result.validityDate().isEmpty(), expression);
            }
          }
          for (var partialDate : List.of("2025", "2025-07")) {
            for (var resource : patientsWithBirthDate(partialDate)) {
              assertTrue(
                  extract(resource, index("Patient.birthDate"), release).validityDate().isEmpty(),
                  partialDate);
            }
          }
        }
      }
      case "R4.3" ->
          assertEquals(
              Optional.of(LocalDate.of(2025, 1, 1)),
              extract(patient(""), index("@2025-01-01")).validityDate());
      case "R4.4" ->
          assertEquals(
              Optional.of(LocalDate.of(2025, 1, 2)),
              extract(patient(""), index("@2025-01-01T23:30:00Z")).validityDate());
      case "R4.5" -> {
        assertEquals(
            Optional.of(LocalDate.of(2025, 1, 1)),
            extract(patient(""), index("@2025-01-01T23:30:00")).validityDate());
      }
      case "R4.6" -> {
        var index = index(" ");
        for (var release : List.of(FhirRelease.asR4(), FhirRelease.asR5())) {
          for (var resource : patientsWithBirthDate(null)) {
            assertInstanceOf(
                IllegalArgumentException.class,
                assertThrows(ParsingException.class, () -> extract(resource, index, release))
                    .getCause());
          }
        }
      }
      default -> fail("Unexpected requirement " + requirement);
    }
  }

  static Stream<String> dateCases() {
    return Stream.of("R4.1", "R4.2", "R4.3", "R4.4", "R4.5", "R4.6");
  }

  @Test
  void extractsProfileAndDateFromR4BundleContainingNestedInvoice() {
    var resources =
        List.of(
            FhirResource.fromJson(
                """
                {"resourceType":"Bundle","meta":{"profile":["%s|1.0"]},"type":"collection",
                 "entry":[
                   {"resource":{"resourceType":"Composition","meta":{"profile":["http://example.org/Composition"]},"date":"2026-07-31"}},
                   {"resource":{"resourceType":"Bundle","type":"collection",
                    "entry":[{"resource":{"resourceType":"Invoice","status":"issued"}}]}}
                 ]}
                """
                    .formatted(PROFILE)),
            FhirResource.fromXml(
                """
                <Bundle xmlns="http://hl7.org/fhir">
                  <meta><profile value="%s|1.0"/></meta><type value="collection"/>
                  <entry><resource><Composition><meta><profile value="http://example.org/Composition"/></meta><date value="2026-07-31"/></Composition></resource></entry>
                  <entry><resource><Bundle><type value="collection"/>
                    <entry><resource><Invoice><status value="issued"/></Invoice></resource></entry>
                  </Bundle></resource></entry>
                </Bundle>
                """
                    .formatted(PROFILE)));
    var index = index("Bundle.entry.resource.where(meta.profile.contains('Composition')).date");
    for (var resource : resources) {
      var validity = extract(resource, index, FhirRelease.asR4());
      assertEquals(ProfileCanonical.fromCanonical(PROFILE + "|1.0"), validity.profileCanonical());
      assertEquals(Optional.of(LocalDate.of(2026, 7, 31)), validity.validityDate());
    }
  }

  @Test
  void extractsProfileAndDateFromR4Invoice() {
    var resources =
        List.of(
            FhirResource.fromJson(
                """
                {"resourceType":"Invoice","meta":{"profile":["%s|1.0"]},
                 "status":"issued","date":"2026-07-31"}
                """
                    .formatted(PROFILE)),
            FhirResource.fromXml(
                """
                <Invoice xmlns="http://hl7.org/fhir">
                  <meta><profile value="%s|1.0"/></meta>
                  <status value="issued"/><date value="2026-07-31"/>
                </Invoice>
                """
                    .formatted(PROFILE)));
    var index = index("Invoice.date");
    for (var resource : resources) {
      var validity = extract(resource, index, FhirRelease.asR4());
      assertEquals(ProfileCanonical.fromCanonical(PROFILE + "|1.0"), validity.profileCanonical());
      assertEquals(Optional.of(LocalDate.of(2026, 7, 31)), validity.validityDate());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource("packageCases")
  void selectsModulePackages(String requirement) {
    var index = index("Patient.birthDate");
    var selector = new ValidationPackageSelector(index);
    var resource = patient(",\"birthDate\":\"2025-01-02\"");
    var release = FhirRelease.asR4();
    var options = ValidationOptions.defaultConfiguration();
    var date = LocalDate.of(2025, 1, 2);
    var packages = List.of("example#1.0.0", "dependency#2.0.0");
    switch (requirement) {
      case "R5.1" -> {
        when(index.getPackageGroupForDate(PROFILE, "1.0", date))
            .thenReturn(
                Optional.of(
                    new ValidationModuleIndex.PackageGroupSelection(
                        "group", packages, List.of(), List.of())));
        assertEquals(packages, selector.selectForResource(resource, release, options).packages());
        verify(index).getPackageGroupForDate(PROFILE, "1.0", date);
        verify(index, never()).getFallbackPackageGroup(anyString(), anyString());
      }
      case "R5.2" -> {
        when(index.getFallbackPackageGroup(PROFILE, "1.0"))
            .thenReturn(
                Optional.of(
                    new ValidationModuleIndex.PackageGroupSelection(
                        "group", packages, List.of(), List.of())));
        for (var expression :
            List.of("Patient.birthDate", "???", "(@2025-01-01 | @2025-01-02)", "'not a date'")) {
          when(index.getValidityDateSource(PROFILE, "1.0")).thenReturn(Optional.of(expression));
          for (var birthDate : List.of("2025", "2025-07")) {
            for (var input : patientsWithBirthDate(birthDate)) {
              assertEquals(
                  packages, selector.selectForResource(input, release, options).packages());
            }
          }
        }
        assertEquals(
            packages, selector.selectForResource(patient(""), release, options).packages());
        verify(index, atLeastOnce()).getFallbackPackageGroup(PROFILE, "1.0");
        verify(index, never()).getPackageGroupForDate(anyString(), anyString(), any());
      }
      case "R5.3" -> {
        assertThrows(
            ProfileOutsideValidityPeriodException.class,
            () -> selector.selectForResource(resource, release, options));
        when(index.getValidityDateSource(PROFILE, "1.0")).thenReturn(Optional.empty());
        when(index.getFallbackPackageGroup(PROFILE, "1.0")).thenReturn(Optional.empty());
        var profilelessResource = patient("");
        assertThrows(
            ProfileOutsideValidityPeriodException.class,
            () -> selector.selectForResource(profilelessResource, release, options));
        when(index.getValidityDateSource(PROFILE, "1.0"))
            .thenReturn(Optional.of("Patient.birthDate"));
        when(index.getPackageGroupForDate(PROFILE, "1.0", date))
            .thenReturn(
                Optional.of(
                    new ValidationModuleIndex.PackageGroupSelection(
                        "empty-group", List.of(), List.of(), List.of())));
        assertThrows(
            ProfileOutsideValidityPeriodException.class,
            () -> selector.selectForResource(resource, release, options));
      }
      case "R5.4" -> {
        var ignored =
            new ValidationOptions(
                null,
                null,
                ValidationOptions.ValidationMessagesFilterStrategy.KEEP_ALL,
                ValidationOptions.ProfileValidityPeriodCheckStrategy.IGNORE);
        assertEquals(List.of(), selector.selectForResource(resource, release, ignored).packages());
      }
      case "R5.5" -> {
        var uninitialized = new ValidationPackageSelector();
        assertThrows(
            NullPointerException.class,
            () -> uninitialized.selectForResource(resource, release, options));
      }
      case "R5.6" -> {
        var missing = FhirResource.fromJson("{\"resourceType\":\"Patient\"}");
        assertInstanceOf(
            MissingProfileDefinitionException.class,
            assertThrows(
                    ParsingException.class,
                    () -> selector.selectForResource(missing, release, options))
                .getCause());
        verify(index, never()).getPackageGroupForDate(anyString(), anyString(), any());
        verify(index, never()).getFallbackPackageGroup(anyString(), anyString());
      }
      case "R5.7" -> {
        var unsupported = ProfileCanonical.fromCanonical(OVERRIDE + "|2.0");
        when(index.resolveProfileVersion(unsupported)).thenReturn(Optional.empty());
        when(index.errorOnUnknownProfile()).thenReturn(false);
        when(index.isProfileVersionDefined(unsupported)).thenReturn(false);
        assertTrue(
            selector
                .selectForResource(
                    FhirResource.fromJson(
                        "{\"resourceType\":\"Patient\",\"meta\":{\"profile\":[\""
                            + unsupported.value()
                            + "\"]}}"),
                    release,
                    options)
                .packages()
                .isEmpty());
      }
      case "R5.8" -> {
        var shortProfile = ProfileCanonical.fromCanonical(PROFILE + "|1.0");
        var resolvedProfile = ProfileCanonical.fromCanonical(PROFILE + "|1.0.3");
        when(index.resolveProfileVersion(shortProfile)).thenReturn(Optional.of(resolvedProfile));
        when(index.getFallbackPackageGroup(PROFILE, "1.0.3"))
            .thenReturn(
                Optional.of(
                    new ValidationModuleIndex.PackageGroupSelection(
                        "group", packages, List.of(), List.of())));
        assertEquals(
            packages, selector.selectForResource(patient(""), release, options).packages());
        verify(index).getFallbackPackageGroup(PROFILE, "1.0.3");
      }
      case "R5.9" -> {
        var profilelessBundle =
            FhirResource.fromJson(
                """
                {"resourceType":"Bundle","type":"collection","entry":[{"resource":{
                  "resourceType":"Patient","meta":{"profile":["%s|1.0"]}
                }}]}
                """
                    .formatted(PROFILE));
        var soleGroup =
            new ValidationModuleIndex.PackageGroupSelection(
                "only-group", packages, List.of(), List.of());
        when(index.getSolePackageGroup()).thenReturn(Optional.of(soleGroup));

        var selection = selector.selectForResource(profilelessBundle, release, options);
        assertEquals(Optional.of("only-group"), selection.packageGroup());
        assertEquals(packages, selection.packages());
        verify(index, never()).resolveProfileVersion(any(ProfileCanonical.class));

        when(index.getSolePackageGroup()).thenReturn(Optional.empty());
        var failure =
            assertThrows(
                ParsingException.class,
                () -> selector.selectForResource(profilelessBundle, release, options));
        assertInstanceOf(MissingProfileDefinitionException.class, failure.getCause());
      }
      default -> fail("Unexpected requirement " + requirement);
    }
  }

  static Stream<String> packageCases() {
    return Stream.of("R5.1", "R5.2", "R5.3", "R5.4", "R5.5", "R5.6", "R5.7", "R5.8", "R5.9");
  }

  static ValidationModuleIndex index(String locator) {
    var index = mock(ValidationModuleIndex.class);
    when(index.isProfileDefined(PROFILE)).thenReturn(true);
    when(index.isProfileDefined(OVERRIDE)).thenReturn(true);
    when(index.isProfileVersionDefined(any(ProfileCanonical.class))).thenReturn(true);
    when(index.resolveProfileVersion(any(ProfileCanonical.class)))
        .thenAnswer(invocation -> Optional.of(invocation.getArgument(0)));
    when(index.errorOnUnknownProfile()).thenReturn(true);
    when(index.getValidityDateSource(anyString(), anyString()))
        .thenReturn(Optional.ofNullable(locator));
    return index;
  }

  static FhirResource patient(String extraFields) {
    return FhirResource.fromJson(
        "{\"resourceType\":\"Patient\",\"meta\":{\"profile\":[\""
            + PROFILE
            + "|1.0\"]}"
            + extraFields
            + "}");
  }

  static de.gematik.refv.lib.fhir_context.entity.ProfileValidity extract(
      FhirResource resource, ValidationModuleIndex index) {
    return extract(resource, index, FhirRelease.asR4());
  }

  static de.gematik.refv.lib.fhir_context.entity.ProfileValidity extract(
      FhirResource resource, ValidationModuleIndex index, FhirRelease release) {
    return ProfileValidityExtractor.defaultExtractor()
        .extractProfileValidity(resource, release, ValidationOptions.defaultConfiguration(), index);
  }

  static List<FhirResource> patientsWithBirthDate(String birthDate) {
    var jsonField = birthDate == null ? "" : ",\"birthDate\":\"%s\"".formatted(birthDate);
    var xmlField = birthDate == null ? "" : "<birthDate value=\"%s\"/>".formatted(birthDate);
    return List.of(
        patient(jsonField),
        FhirResource.fromXml(
            """
            <Patient xmlns="http://hl7.org/fhir">
              <meta><profile value="%s|1.0"/></meta>
              %s
            </Patient>
            """
                .formatted(PROFILE, xmlField)));
  }

  static ValidationOptions options(String profile, Pattern filter) {
    return new ValidationOptions(
        ProfileCanonical.fromCanonical(profile),
        filter,
        ValidationOptions.ValidationMessagesFilterStrategy.KEEP_ALL,
        ValidationOptions.ProfileValidityPeriodCheckStrategy.VALIDATE);
  }
}

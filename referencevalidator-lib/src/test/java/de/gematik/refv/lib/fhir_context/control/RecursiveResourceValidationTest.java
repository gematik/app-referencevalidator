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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import de.gematik.refv.lib.exceptions.ValidationException;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.FhirRelease;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.MessageId;
import de.gematik.refv.lib.fhir_context.entity.ModuleProfilePolicy;
import de.gematik.refv.lib.fhir_context.entity.PackageDownloadConfiguration;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.fhir_context.entity.ValidationPolicyConfiguration;
import de.gematik.refv.lib.fhir_context.entity.ValidationPolicyConfiguration.RecursiveModePolicy;
import de.gematik.refv.lib.package_resolver.entity.PackageId;
import de.gematik.refv.lib.package_resolver.entity.ResolvedPackage;
import de.gematik.refv.lib.validation.entity.FhirResource;
import de.gematik.refv.lib.validation.entity.ProfileCanonical;
import de.gematik.refv.valmodule.api.entity.PackageGroup;
import de.gematik.refv.valmodule.api.entity.PackageGroupReference;
import de.gematik.refv.valmodule.api.entity.ProfileDefinition;
import de.gematik.refv.valmodule.api.entity.ProfileFamily;
import de.gematik.refv.valmodule.api.entity.ProfileVersion;
import de.gematik.refv.valmodule.api.entity.ValidationModuleManifest;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

class RecursiveResourceValidationTest {
  private static final String PROFILE =
      "http://example.org/StructureDefinition/ActivePatient|1.0.0";
  private static final String SHORT_PROFILE =
      "http://example.org/StructureDefinition/ActivePatient|1.0";
  private static final String VERSIONED_PARAMETERS_PROFILE =
      "http://example.org/StructureDefinition/VersionedRecursiveParameters|1.0.0";
  private static final String VERSIONED_PATIENT_PROFILE =
      "http://example.org/StructureDefinition/ActivePatient";
  private static final String GENDER_PROFILE =
      "http://example.org/StructureDefinition/PatientGender";
  private static final String PATIENT_ORGANIZATION_PROFILE =
      "http://example.org/StructureDefinition/PatientOrganizationReference|1.0.0";
  private static final String ORGANIZATION_NAME_PROFILE =
      "http://example.org/StructureDefinition/OrganizationName|1.0.0";
  private static final String PATIENT_ORGANIZATION_ALTERNATIVES_PROFILE =
      "http://example.org/StructureDefinition/PatientOrganizationAlternatives|1.0.0";
  private static final String PATIENT_ORGANIZATION_BASE_ALTERNATIVE_PROFILE =
      "http://example.org/StructureDefinition/PatientOrganizationBaseAlternative|1.0.0";
  private static final String DATE_BOUND_BUNDLE_PROFILE =
      "http://example.org/StructureDefinition/DateBoundBundle|1.0.0";
  private static final String DATE_BOUND_PRESCRIPTION_PROFILE =
      "http://example.org/StructureDefinition/DateBoundPrescription|1.0.0";
  private static final String ORGANIZATION_URL = "https://example.org/fhir/Organization/org1";
  private static final String PATIENT_FULL_URL = "urn:uuid:7acf2d71-95df-43d0-89df-873492c7d27a";
  private static final String ORGANIZATION_FULL_URL =
      "urn:uuid:3f8f2f47-a15b-4ee7-81dc-f34129bf0c40";
  private static final String CHILD_PATH =
      "Bundle.entry[0].resource.parameter[0].part[0].part[0].resource.entry[0].resource";

  @TempDir Path temporaryDirectory;

  @ParameterizedTest
  @MethodSource("formatsAndReleases")
  void nestedChildrenUseTheirOwnProfilesOnlyWhenRecursionIsAllowed(FhirRelease release, boolean xml)
      throws Exception {
    var resource = nestedResource(xml);
    var packageToLoad = profilePackage(release);
    // A root profile must not be passed on to children of different resource types.
    var rootProfiles =
        List.of(ProfileCanonical.fromCanonical("http://hl7.org/fhir/StructureDefinition/Bundle"));
    try (var context = context(release, RecursiveModePolicy.DISALLOWED, packageToLoad)) {
      var parentMessages = context.validate(resource, rootProfiles).messages();
      assertFalse(
          parentMessages.stream().anyMatch(RecursiveResourceValidationTest::isChildMessage));
    }
    try (var context = context(release, RecursiveModePolicy.ALLOWED, packageToLoad)) {
      var messages = context.validate(resource, rootProfiles).messages();
      var errors = messages.stream().filter(RecursiveResourceValidationTest::isChildError).toList();
      // Both profiles are violated: active must be true, and gender is required.
      assertEquals(
          2L,
          errors.stream()
              .filter(message -> message.messageContent().startsWith(CHILD_PATH + ":"))
              .count(),
          messages::toString);
      assertTrue(
          messages.stream()
              .anyMatch(
                  message -> message.messageContent().startsWith("Bundle.entry[1].resource:")),
          messages::toString);
    }
  }

  @Test
  void embeddedDateOnlyDateTimeUsesTheParentPackageGroup() throws Exception {
    var packageToLoad = dateBoundPackage(FhirRelease.asR4());
    var bundle =
        FhirResource.fromJson(
            """
            {"resourceType":"Bundle",
             "meta":{"profile":["%s"]},
             "type":"collection","timestamp":"2025-12-31T12:00:00+01:00",
             "entry":[{"fullUrl":"urn:uuid:1e28b414-6da2-4d61-9a9f-7c399e40dbac",
               "resource":{"resourceType":"MedicationRequest","id":"1e28b414-6da2-4d61-9a9f-7c399e40dbac",
                 "meta":{"profile":["%s"]},
                 "contained":[{"resourceType":"Patient","id":"patient"}],
                 "status":"active","intent":"order",
                 "medicationCodeableConcept":{"text":"Medication"},
                 "subject":{"reference":"#patient"},"authoredOn":"2025-12-31"
               }}]}
            """
                .formatted(DATE_BOUND_BUNDLE_PROFILE, DATE_BOUND_PRESCRIPTION_PROFILE));

    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDatedGroups())) {
      assertNoErrors(context.validate(bundle, List.of()).messages());
    }
  }

  @Test
  void embeddedTimezoneDateUsesItsBerlinCalendarDateForPackageGroupCheck() throws Exception {
    var packageToLoad = dateBoundPackage(FhirRelease.asR4());
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"request","resource":{
              "resourceType":"MedicationRequest",
              "meta":{"profile":["%s"]},
              "contained":[{"resourceType":"Patient","id":"patient"}],
              "status":"active","intent":"order",
              "medicationCodeableConcept":{"text":"Medication"},
              "subject":{"reference":"#patient"},
              "authoredOn":"2026-01-01T00:30:00+02:00"
            }}]}
            """
                .formatted(DATE_BOUND_PRESCRIPTION_PROFILE));

    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDatedGroups())) {
      assertNoErrors(context.validate(resource, List.of(), "before-2026").messages());
    }
  }

  @Test
  void embeddedProfileUsesOpenEndedGroupWhenItsDateSourceIsNotUsable() throws Exception {
    var packageToLoad = profilePackage(FhirRelease.asR4());
    var patientFields =
        List.of(
            "", ",\"name\":[{\"given\":[\"Ada\"]}]", ",\"name\":[{\"given\":[\"Ada\",\"Grace\"]}]");

    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDateSource("name.given"))) {
      for (var fields : patientFields) {
        var resource =
            FhirResource.fromJson(
                """
                {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
                  "resourceType":"Patient","meta":{"profile":["%s"]},"active":true%s
                }}]}
                """
                    .formatted(PROFILE, fields));
        assertNoErrors(context.validate(resource, List.of(), "from-2026").messages());
      }
    }
  }

  @Test
  void embeddedProfileDateWithoutAMatchingPackageGroupFails() throws Exception {
    var packageToLoad = dateBoundPackage(FhirRelease.asR4());
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"request","resource":{
              "resourceType":"MedicationRequest",
              "meta":{"profile":["%s"]},
              "contained":[{"resourceType":"Patient","id":"patient"}],
              "status":"active","intent":"order",
              "medicationCodeableConcept":{"text":"Medication"},
              "subject":{"reference":"#patient"},"authoredOn":"2019-01-01"
            }}]}
            """
                .formatted(DATE_BOUND_PRESCRIPTION_PROFILE));

    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDatedGroups())) {
      var noProfiles = List.<ProfileCanonical>of();
      var exception =
          assertThrows(
              ValidationException.class,
              () -> context.validate(resource, noProfiles, "before-2026"));
      assertTrue(exception.getMessage().contains("has no package group for date 2019-01-01"));
    }
  }

  @Test
  void aggregatesParentErrorsAndCoreValidationOfProfilelessChildren() throws Exception {
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Bundle","entry":[{"fullUrl":"%s","resource":{"resourceType":"Patient","gender":"invalid"}}]}
            """
                .formatted(PATIENT_FULL_URL));
    try (var context =
        context(
            FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, profilePackage(FhirRelease.asR4()))) {
      var messages = context.validate(resource, List.of()).messages();
      assertTrue(
          messages.stream()
              .anyMatch(
                  message -> message.severity() == IssueSeverity.ERROR && !isChildMessage(message)),
          messages::toString);
      assertTrue(
          messages.stream().anyMatch(RecursiveResourceValidationTest::isChildError),
          messages::toString);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://example.org/missing|9.0",
        "http://example.org/StructureDefinition/ActivePatient|9.0"
      })
  void unavailableChildProfileProducesTheSameFailureAsAnUnavailableRootProfile(String canonical)
      throws Exception {
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
              "resourceType":"Patient","meta":{"profile":["%s"]}
            }}]}
            """
                .formatted(canonical));
    try (var context =
        context(
            FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, profilePackage(FhirRelease.asR4()))) {
      List<ProfileCanonical> profiles = List.of();
      var exception =
          assertThrows(ValidationException.class, () -> context.validate(resource, profiles));
      assertTrue(exception.getMessage().contains(canonical), exception.getMessage());
    }
  }

  @DisplayName(
      "Warns and continues for unsupported root and embedded profiles when the module allows them")
  @ParameterizedTest
  @CsvSource({"false, false", "true, true"})
  void unsupportedProfilesWarnAndContinue(boolean embedded, boolean recursive) throws Exception {
    var canonical = "http://other.example/StructureDefinition/Unknown|9.0.0";
    var resource =
        embedded
            ? FhirResource.fromJson(
                """
                {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
                  "resourceType":"Patient","meta":{"profile":["%s"]},"active":true
                }}]}
                """
                    .formatted(canonical))
            : FhirResource.fromJson(
                """
                {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
                """
                    .formatted(canonical));
    try (var context =
        context(
            FhirRelease.asR4(),
            recursive ? RecursiveModePolicy.ALLOWED : RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(false))) {
      var messages = context.validate(resource, List.of()).messages();
      assertTrue(
          messages.stream()
              .anyMatch(message ->
                  message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())
                      && message.severity() == IssueSeverity.WARNING
                      && message.messageContent().contains(canonical)
                      && message.messageContent().contains("no module profile validation")),
          messages::toString);
      assertNoErrors(messages);
    }
  }

  @DisplayName("Rejects unsupported root and embedded profiles when the module requires them")
  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void unsupportedProfilesFailWhenModuleRequiresKnownProfiles(boolean embedded) throws Exception {
    var canonical = "http://other.example/StructureDefinition/Unknown|9.0.0";
    var profiles = List.<ProfileCanonical>of();
    var resource =
        embedded
            ? FhirResource.fromJson(
                """
                {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
                  "resourceType":"Patient","meta":{"profile":["%s"]},"active":true
                }}]}
                """
                    .formatted(canonical))
            : FhirResource.fromJson(
                """
                {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
                """
                    .formatted(canonical));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.ALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(true))) {
      var exception =
          assertThrows(ValidationException.class, () -> context.validate(resource, profiles));
      assertTrue(exception.getMessage().contains("not supported by the validation module"));
    }
  }

  @DisplayName("Continues with core validation when an unavailable embedded profile is permitted")
  @Test
  void unavailableModuleProfileWarnsInWarningMode() throws Exception {
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
              "resourceType":"Patient","meta":{"profile":["%s"]},"active":true
            }}]}
            """
                .formatted(
                    "https://gematik.de/fhir/unavailable/StructureDefinition/Missing|1.0.0"));
    var profiles = List.<ProfileCanonical>of();
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.ALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(false))) {
      var messages = context.validate(resource, profiles).messages();
      assertTrue(
          messages.stream()
              .anyMatch(message ->
                  message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())
                      && message.severity() == IssueSeverity.WARNING
                      && message.messageContent().contains("Missing|1.0.0")),
          messages::toString);
      assertNoErrors(messages);
    }
  }

  @Test
  void embeddedProfileDateMustSelectTheParentPackageGroup() throws Exception {
    var packageToLoad = profilePackage(FhirRelease.asR4());
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
              "resourceType":"Patient","meta":{"profile":["%s"]},
              "birthDate":"2026-03-01","active":true
            }}]}
            """
                .formatted(PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDatedGroups())) {
      var noProfiles = List.<ProfileCanonical>of();
      var exception =
          assertThrows(
              ValidationException.class,
              () -> context.validate(resource, noProfiles, "before-2026"));
      assertTrue(exception.getMessage().contains("requires package group 'from-2026'"));
    }
  }

  @Test
  void embeddedProfileDateMaySelectTheSamePackageGroupAsTheParent() throws Exception {
    var packageToLoad = profilePackage(FhirRelease.asR4());
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
              "resourceType":"Patient","meta":{"profile":["%s"]},
              "birthDate":"2025-03-01","active":true
            }}]}
            """
                .formatted(PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            packageToLoad,
            moduleProfilePolicyWithDatedGroups())) {
      var messages = context.validate(resource, List.of(), "before-2026").messages();
      assertNoErrors(messages);
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "Organization/org1",
        "https://example.org/fhir/Organization/org1",
        "urn:uuid:3f8f2f47-a15b-4ee7-81dc-f34129bf0c40"
      })
  void childTargetProfileResolvesSiblingReferenceInOwningBundle(String reference) throws Exception {
    var packageToLoad = profilePackage(FhirRelease.asR4());
    try (var context = context(FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, packageToLoad)) {
      var validMessages =
          context.validate(bundleWithOrganizationReference(reference, true), List.of()).messages();
      assertNoErrors(validMessages);

      var invalidMessages =
          context.validate(bundleWithOrganizationReference(reference, false), List.of()).messages();
      assertTrue(
          invalidMessages.stream().anyMatch(RecursiveResourceValidationTest::isError),
          "Expected the Organization target profile to reject a missing name: " + invalidMessages);

      var wrongTargetNameMessages =
          context
              .validate(bundleWithOrganizationReference(reference, true, "Other"), List.of())
              .messages();
      assertTrue(
          wrongTargetNameMessages.stream().anyMatch(RecursiveResourceValidationTest::isError),
          "Expected the child's resolve() invariant to reject the target name: "
              + wrongTargetNameMessages);
    }
  }

  @ParameterizedTest
  @CsvSource({"Alpha, true", "Beta, false"})
  void referenceTargetProfileAlternativesAreFilteredByDeclaredMetaProfile(
      String declaredProfile, boolean expectError) throws Exception {
    var packageToLoad = referenceAlternativePackage(FhirRelease.asR4());
    var patient =
        FhirResource.fromJson(
            """
            {"resourceType":"Patient",
             "meta":{"profile":["%s"]},
             "contained":[{"resourceType":"Organization","id":"org",
               "meta":{"profile":["http://example.org/StructureDefinition/OrganizationName%s|1.0.0"]},
               "name":"Beta"}],
             "managingOrganization":{"reference":"#org"}}
            """
                .formatted(PATIENT_ORGANIZATION_ALTERNATIVES_PROFILE, declaredProfile));

    try (var context = context(FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, packageToLoad)) {
      var messages = context.validate(patient, List.of()).messages();

      assertEquals(
          expectError,
          messages.stream().anyMatch(RecursiveResourceValidationTest::isError),
          messages::toString);
      assertEquals(
          expectError,
          messages.stream()
              .anyMatch(message -> message.messageId().equals("Reference_REF_CantMatchChoice")),
          messages::toString);
      assertFalse(
          messages.stream()
              .anyMatch(message ->
                  message.messageContent().startsWith("Resolved reference target declares")),
          messages::toString);
    }
  }

  @Test
  void declaredProfileMayMatchAnAllowedBaseReferenceTargetProfile() throws Exception {
    var packageToLoad = referenceAlternativePackage(FhirRelease.asR4());
    var patient =
        FhirResource.fromJson(
            """
            {"resourceType":"Patient",
             "meta":{"profile":["%s"]},
             "contained":[{"resourceType":"Organization","id":"org",
               "meta":{"profile":["http://example.org/StructureDefinition/OrganizationNameAlpha|1.0.0"]},
               "name":"Alpha"}],
             "managingOrganization":{"reference":"#org"}}
            """
                .formatted(PATIENT_ORGANIZATION_BASE_ALTERNATIVE_PROFILE));

    try (var context = context(FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, packageToLoad)) {
      var messages = context.validate(patient, List.of()).messages();

      assertFalse(
          messages.stream()
              .anyMatch(message -> message.messageId().equals("Reference_REF_CantMatchChoice")),
          messages::toString);
    }
  }

  @Test
  void embeddedProfileOutsideModuleFamiliesIsValidatedWhenLoadedInContext() throws Exception {
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicyWithUnrelatedFamily())) {
      var messages =
          context
              .validate(bundleWithOrganizationReference("Organization/org1", true), List.of())
              .messages();

      assertNoErrors(messages);
      assertFalse(
          messages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          messages::toString);
    }
  }

  @Test
  void childTargetProfileResolvesSiblingInsideNestedBundle() throws Exception {
    var nestedBundle =
        FhirResource.fromJson(
            """
            {
              "resourceType":"Bundle","type":"collection","entry":[{
                "fullUrl":"urn:uuid:1a50bd8c-bb6d-4c97-9caf-141f970e00fa",
                "resource":{
                  "resourceType":"Bundle","type":"collection","entry":[
                    {"fullUrl":"%s","resource":{
                      "resourceType":"Patient","id":"patient1",
                      "meta":{"profile":["%s"]},
                      "managingOrganization":{"reference":"urn:uuid:3f8f2f47-a15b-4ee7-81dc-f34129bf0c40"}
                    }},
                    {"fullUrl":"%s","resource":{
                      "resourceType":"Organization","id":"org1","name":"Acme"
                    }}
                  ]
                }
              }]
            }
            """
                .formatted(PATIENT_FULL_URL, PATIENT_ORGANIZATION_PROFILE, ORGANIZATION_FULL_URL));

    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.ALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(false))) {
      var messages = context.validate(nestedBundle, List.of()).messages();
      assertNoErrors(messages);
    }
  }

  @Test
  void standaloneAndEmbeddedResourcesBothEnforceTheirDeclaredProfile() throws Exception {
    var standalone =
        FhirResource.fromJson(
            """
            {"resourceType":"Patient","id":"patient1",
             "meta":{"profile":["%s"]},"active":false}
            """
                .formatted(PROFILE));
    var contained =
        FhirResource.fromJson(
            """
            {"resourceType":"Bundle","type":"collection","entry":[{
              "fullUrl":"%s","resource":{
                "resourceType":"Patient","id":"patient1",
                "meta":{"profile":["%s"]},"active":false
              }
            }]}
            """
                .formatted(PATIENT_FULL_URL, PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.ALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(false))) {
      var standaloneMessages =
          context.validate(standalone, List.of(ProfileCanonical.fromCanonical(PROFILE))).messages();
      var containedMessages = context.validate(contained, List.of()).messages();

      assertTrue(standaloneMessages.stream().anyMatch(RecursiveResourceValidationTest::isError));
      assertTrue(
          containedMessages.stream()
              .anyMatch(message ->
                  isError(message)
                      && message.messageContent().startsWith("Bundle.entry[0].resource:")),
          containedMessages::toString);
    }
  }

  @DisplayName(
      "Resolves a short canonical to the highest loaded patch and validates its unchanged canonical")
  @ParameterizedTest
  @CsvSource({"false, false", "true, true"})
  void shortProfileCanonicalUsesHighestLoadedPatch(boolean embedded, boolean recursive)
      throws Exception {
    var resource =
        embedded
            ? FhirResource.fromJson(
                """
                {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
                  "resourceType":"Patient","meta":{"profile":["%s"]},"active":true
                }}]}
                """
                    .formatted(SHORT_PROFILE))
            : FhirResource.fromJson(
                """
                {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
                """
                    .formatted(SHORT_PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            recursive ? RecursiveModePolicy.ALLOWED : RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4()),
            moduleProfilePolicy(false))) {
      var messages = context.validate(resource, List.of()).messages();
      assertTrue(
          messages.stream()
              .anyMatch(message ->
                  message.severity() == IssueSeverity.ERROR
                      && message.messageId().equals("_DT_Fixed_Wrong")),
          messages::toString);
      assertFalse(
          messages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          messages::toString);

      var exactProfileResource =
          FhirResource.fromJson(
              """
              {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
              """
                  .formatted(PROFILE));
      var exactProfileMessages = context.validate(exactProfileResource, List.of()).messages();
      assertFalse(
          exactProfileMessages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          exactProfileMessages::toString);
    }
  }

  @Test
  void shortProfileCanonicalPrefersLoadedExactMinorVersion() throws Exception {
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
            """
                .formatted(SHORT_PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4(), List.of("1.0", "1.0.3")),
            moduleProfilePolicy(false))) {
      var messages = context.validate(resource, List.of()).messages();

      assertNoErrors(messages);
      assertFalse(
          messages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          messages::toString);
    }
  }

  @ParameterizedTest
  @CsvSource({"1.3, true", "1.4, false"})
  void embeddedProfileVersionSelectsMatchingParentAlternativeForSharedCanonicalUrl(
      String version, boolean active) throws Exception {
    var packageToLoad = versionedProfilePackage(FhirRelease.asR4());
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
              "resourceType":"Patient","meta":{"profile":["%s|%s"]},"active":%s
            }}]}
            """
                .formatted(VERSIONED_PATIENT_PROFILE, version, active));
    try (var context = context(FhirRelease.asR4(), RecursiveModePolicy.ALLOWED, packageToLoad)) {
      var messages =
          context
              .validate(
                  resource, List.of(ProfileCanonical.fromCanonical(VERSIONED_PARAMETERS_PROFILE)))
              .messages();

      assertNoErrors(messages);
    }
  }

  @ParameterizedTest
  @CsvSource({"1.4, 1.4, true", "1.4, 1.4.4, true", "1.4, 1.3, false", "1.4.1, 1.4.4, false"})
  void parentProfileAlternativeMatchingIncludesCanonicalVersion(
      String declaredVersion, String allowedVersion, boolean expected) {
    var canonical = "https://fhir.kbv.de/StructureDefinition/KBV_PR_FOR_Medication|%s";

    assertEquals(
        expected,
        RecursiveInstanceValidator.profilesMatch(
            canonical.formatted(declaredVersion), canonical.formatted(allowedVersion)));
  }

  @Test
  void profileAlternativeMatchingAllowsMissingVersionsButRequiresMatchingCanonicalUrls() {
    var canonical = "https://fhir.kbv.de/StructureDefinition/Medication";

    assertTrue(RecursiveInstanceValidator.profilesMatch(canonical, canonical + "|1.4.0"));
    assertFalse(
        RecursiveInstanceValidator.profilesMatch(
            canonical + "|1.4.0", "https://example.org/StructureDefinition/Medication|1.4.0"));
    assertFalse(
        RecursiveInstanceValidator.profilesMatch(canonical + "|1.4.0", canonical + "|1.5.0"));
  }

  @ParameterizedTest
  @CsvSource({"false, false", "true, true"})
  void versionlessProfileUsesHighestLoadedPatchWhenDefaultIsUnavailable(
      boolean embedded, boolean recursive) throws Exception {
    var profileCanonical = "http://example.org/StructureDefinition/ActivePatient";
    var resource =
        embedded
            ? FhirResource.fromJson(
                """
                {"resourceType":"Parameters","parameter":[{"name":"patient","resource":{
                  "resourceType":"Patient","meta":{"profile":["%s"]},"active":true
                }}]}
                """
                    .formatted(profileCanonical))
            : FhirResource.fromJson(
                """
                {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
                """
                    .formatted(profileCanonical));
    try (var context =
        context(
            FhirRelease.asR4(),
            recursive ? RecursiveModePolicy.ALLOWED : RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4(), List.of("1.0.0", "1.0.3")),
            moduleProfilePolicy(false, "1.0.2"))) {
      var messages = context.validate(resource, List.of()).messages();

      assertTrue(
          messages.stream().anyMatch(message -> message.messageId().equals("_DT_Fixed_Wrong")),
          messages::toString);
      assertFalse(
          messages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          messages::toString);
    }
  }

  @Test
  void versionlessProfileWithoutModulePolicyUsesHighestLoadedVersion() throws Exception {
    var resource =
        FhirResource.fromJson(
            """
            {"resourceType":"Patient","meta":{"profile":["%s"]},"active":true}
            """
                .formatted(VERSIONED_PATIENT_PROFILE));
    try (var context =
        context(
            FhirRelease.asR4(),
            RecursiveModePolicy.DISALLOWED,
            profilePackage(FhirRelease.asR4()))) {
      var messages = context.validate(resource, List.of()).messages();

      assertTrue(
          messages.stream().anyMatch(message -> message.messageId().equals("_DT_Fixed_Wrong")),
          messages::toString);
      assertFalse(
          messages.stream()
              .anyMatch(
                  message -> message.messageId().equals(MessageId.UNSUPPORTED_PROFILE.getCode())),
          messages::toString);
    }
  }

  static Stream<Arguments> formatsAndReleases() {
    return Stream.of(
        Arguments.of(FhirRelease.asR4(), false),
        Arguments.of(FhirRelease.asR4(), true),
        Arguments.of(FhirRelease.asR5(), false),
        Arguments.of(FhirRelease.asR5(), true));
  }

  private static boolean isChildMessage(ResultMessage message) {
    return message.messageContent().startsWith("Bundle.entry[");
  }

  private static boolean isChildError(ResultMessage message) {
    return isChildMessage(message) && message.severity() == IssueSeverity.ERROR;
  }

  private static void assertNoErrors(Collection<ResultMessage> messages) {
    assertFalse(
        messages.stream().anyMatch(RecursiveResourceValidationTest::isError), messages::toString);
  }

  private static boolean isError(ResultMessage message) {
    return message.severity() == IssueSeverity.ERROR || message.severity() == IssueSeverity.FATAL;
  }

  private DefaultValidationContext context(
      FhirRelease release, RecursiveModePolicy recursion, ResolvedPackage packageToLoad) {
    return context(release, recursion, packageToLoad, null);
  }

  private DefaultValidationContext context(
      FhirRelease release,
      RecursiveModePolicy recursion,
      ResolvedPackage packageToLoad,
      ModuleProfilePolicy moduleProfilePolicy) {
    var defaults = ContextConfiguration.defaultConfiguration();
    var policy = defaults.validationPolicy();
    var configuration =
        new ContextConfiguration(
            release,
            "en-US",
            defaults.displayBehavior(),
            new PackageDownloadConfiguration(
                PackageDownloadConfiguration.RemoteDownloadPolicy.DISALLOWED,
                temporaryDirectory.resolve("cache")),
            defaults.terminology(),
            new ValidationPolicyConfiguration(
                policy.validationLevelPolicy(),
                policy.unknownCodeSystemsPolicy(),
                policy.exampleCodeSystemsUsagePolicy(),
                policy.exampleUrlsUsagePolicy(),
                policy.exampleRestReferencesPolicy(),
                recursion,
                policy.anyExtensionPolicy(),
                moduleProfilePolicy));
    return new DefaultValidationContext(configuration, List.of(packageToLoad));
  }

  private ModuleProfilePolicy moduleProfilePolicy(boolean errorOnUnknownProfile) {
    return moduleProfilePolicy(errorOnUnknownProfile, "1.0.0");
  }

  private ModuleProfilePolicy moduleProfilePolicy(
      boolean errorOnUnknownProfile, String defaultVersion) {
    var group = new PackageGroup(List.of("recursive-test#1.0.0"), null);
    var version =
        new ProfileVersion(
            List.of(new PackageGroupReference("recursive-test", LocalDate.of(2020, 1, 1), null)));
    var family =
        new ProfileFamily(
            "http://example.org/StructureDefinition",
            defaultVersion,
            Map.of(
                "1.0", version,
                "1.0.0", version,
                "1.0.2", version,
                "1.0.3", version),
            Map.of());
    var manifest =
        new ValidationModuleManifest(
            "3.0",
            "recursive-test",
            "1.0.0",
            "test",
            "test",
            "",
            errorOnUnknownProfile,
            false,
            false,
            List.of(),
            Map.of("recursive-test", group),
            Map.of(),
            Map.of("recursive-test", family),
            List.of(),
            List.of());
    return ModuleProfilePolicy.fromManifest(manifest);
  }

  private ModuleProfilePolicy moduleProfilePolicyWithDatedGroups() {
    var packageGroups =
        Map.of(
            "before-2026", new PackageGroup(List.of("recursive-test#1.0.0"), null),
            "from-2026", new PackageGroup(List.of("recursive-test#1.0.0"), null));
    var profileVersion =
        new ProfileVersion(
            List.of(
                new PackageGroupReference(
                    "before-2026", LocalDate.of(2020, 1, 1), LocalDate.of(2025, 12, 31)),
                new PackageGroupReference("from-2026", LocalDate.of(2026, 1, 1), null)));
    var family =
        new ProfileFamily(
            "http://example.org/StructureDefinition",
            "1.0.0",
            Map.of("1.0.0", profileVersion),
            Map.of(
                "ActivePatient", new ProfileDefinition("birthDate", null),
                "DateBoundBundle", new ProfileDefinition("timestamp", null),
                "DateBoundPrescription", new ProfileDefinition("authoredOn", null)));
    var manifest =
        new ValidationModuleManifest(
            "3.0",
            "recursive-test",
            "1.0.0",
            "test",
            "test",
            "",
            true,
            false,
            false,
            List.of(),
            packageGroups,
            Map.of(),
            Map.of("recursive-test", family),
            List.of(),
            List.of());
    return ModuleProfilePolicy.fromManifest(manifest);
  }

  private ModuleProfilePolicy moduleProfilePolicyWithDateSource(String dateSource) {
    var packageGroups =
        Map.of(
            "before-2026", new PackageGroup(List.of("recursive-test#1.0.0"), null),
            "from-2026", new PackageGroup(List.of("recursive-test#1.0.0"), null));
    var profileVersion =
        new ProfileVersion(
            List.of(
                new PackageGroupReference(
                    "before-2026", LocalDate.of(2020, 1, 1), LocalDate.of(2025, 12, 31)),
                new PackageGroupReference("from-2026", LocalDate.of(2026, 1, 1), null)));
    var family =
        new ProfileFamily(
            "http://example.org/StructureDefinition",
            "1.0.0",
            Map.of("1.0.0", profileVersion),
            Map.of("ActivePatient", new ProfileDefinition(dateSource, null)));
    var manifest =
        new ValidationModuleManifest(
            "3.0",
            "recursive-test",
            "1.0.0",
            "test",
            "test",
            "",
            true,
            false,
            false,
            List.of(),
            packageGroups,
            Map.of(),
            Map.of("recursive-test", family),
            List.of(),
            List.of());
    return ModuleProfilePolicy.fromManifest(manifest);
  }

  private ModuleProfilePolicy moduleProfilePolicyWithUnrelatedFamily() {
    var packageGroup = new PackageGroup(List.of("recursive-test#1.0.0"), null);
    var profileVersion =
        new ProfileVersion(
            List.of(new PackageGroupReference("recursive-test", LocalDate.of(2020, 1, 1), null)));
    var family =
        new ProfileFamily(
            "https://module.example.org/StructureDefinition",
            "1.0.0",
            Map.of("1.0.0", profileVersion),
            Map.of());
    var manifest =
        new ValidationModuleManifest(
            "3.0",
            "recursive-test",
            "1.0.0",
            "test",
            "test",
            "",
            true,
            false,
            false,
            List.of(),
            Map.of("recursive-test", packageGroup),
            Map.of(),
            Map.of("recursive-test", family),
            List.of(),
            List.of());
    return ModuleProfilePolicy.fromManifest(manifest);
  }

  private ResolvedPackage profilePackage(FhirRelease release) throws Exception {
    return profilePackage(release, List.of("1.0.0", "1.0.2", "1.0.3"));
  }

  private ResolvedPackage profilePackage(
      FhirRelease release, Collection<String> activePatientVersions) throws Exception {
    var root = temporaryDirectory.resolve("recursive-test#1.0.0");
    var directory = Files.createDirectories(root.resolve("package"));
    Files.writeString(
        directory.resolve("package.json"),
        """
        {"name":"recursive-test","version":"1.0.0","fhirVersions":["%s"]}
        """
            .formatted(release.corePackageVersion()));
    for (var version : activePatientVersions) {
      var constraint = version.equals("1.0.3") ? "\"fixedBoolean\":false" : "\"fixedBoolean\":true";
      writeProfile(directory, release, "ActivePatient", version, "active", constraint);
    }
    writeProfile(directory, release, "PatientGender", "1.0.0", "gender", "\"min\":1");
    writeOrganizationNameProfile(directory, release);
    writePatientOrganizationReferenceProfile(directory, release);
    return new ResolvedPackage(PackageId.parse("recursive-test#1.0.0"), root, List.of());
  }

  private ResolvedPackage dateBoundPackage(FhirRelease release) throws Exception {
    var resolvedPackage = profilePackage(release, List.of());
    var packageDirectory = resolvedPackage.packagePath().resolve("package");
    writeDateBoundProfile(packageDirectory, release, "DateBoundBundle", "Bundle");
    writeDateBoundProfile(packageDirectory, release, "DateBoundPrescription", "MedicationRequest");
    return resolvedPackage;
  }

  private static void writeDateBoundProfile(
      Path directory, FhirRelease release, String name, String resourceType) throws Exception {
    Files.writeString(
        directory.resolve("StructureDefinition-" + name + ".json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/%s",
         "version":"1.0.0","name":"%s","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"%s",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/%s",
         "derivation":"constraint","differential":{"element":[
           {"id":"%s","path":"%s"}]}}
        """
            .formatted(
                name,
                name,
                release.corePackageVersion(),
                resourceType,
                resourceType,
                resourceType,
                resourceType));
  }

  private ResolvedPackage versionedProfilePackage(FhirRelease release) throws Exception {
    var resolvedPackage = profilePackage(release, List.of("1.3.1"));
    var packageDirectory = resolvedPackage.packagePath().resolve("package");
    writeProfile(
        packageDirectory, release, "ActivePatient", "1.4.4", "active", "\"fixedBoolean\":false");
    Files.writeString(
        packageDirectory.resolve("StructureDefinition-VersionedRecursiveParameters.json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/VersionedRecursiveParameters",
         "version":"1.0.0","name":"VersionedRecursiveParameters","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Parameters",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Parameters",
         "derivation":"constraint","differential":{"element":[
           {"id":"Parameters","path":"Parameters"},
           {"id":"Parameters.parameter.resource","path":"Parameters.parameter.resource",
            "type":[{"code":"Resource","targetProfile":[
              "http://example.org/StructureDefinition/ActivePatient|1.3",
              "http://example.org/StructureDefinition/ActivePatient|1.4"]}]}]}}
        """
            .formatted(release.corePackageVersion()));
    return resolvedPackage;
  }

  private ResolvedPackage referenceAlternativePackage(FhirRelease release) throws Exception {
    var resolvedPackage = profilePackage(release, List.of());
    var packageDirectory = resolvedPackage.packagePath().resolve("package");
    writeFixedOrganizationNameProfile(packageDirectory, release, "OrganizationNameAlpha", "Alpha");
    writeFixedOrganizationNameProfile(packageDirectory, release, "OrganizationNameBeta", "Beta");
    Files.writeString(
        packageDirectory.resolve("StructureDefinition-PatientOrganizationAlternatives.json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/PatientOrganizationAlternatives",
         "version":"1.0.0","name":"PatientOrganizationAlternatives","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Patient",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Patient",
         "derivation":"constraint","differential":{"element":[
           {"id":"Patient","path":"Patient"},
           {"id":"Patient.managingOrganization","path":"Patient.managingOrganization",
            "type":[{"code":"Reference","targetProfile":[
              "http://example.org/StructureDefinition/OrganizationNameAlpha|1.0.0",
              "http://example.org/StructureDefinition/OrganizationNameBeta|1.0.0"]}]}]}}
        """
            .formatted(release.corePackageVersion()));
    Files.writeString(
        packageDirectory.resolve("StructureDefinition-PatientOrganizationBaseAlternative.json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/PatientOrganizationBaseAlternative",
         "version":"1.0.0","name":"PatientOrganizationBaseAlternative","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Patient",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Patient",
         "derivation":"constraint","differential":{"element":[
           {"id":"Patient","path":"Patient"},
           {"id":"Patient.managingOrganization","path":"Patient.managingOrganization",
           "type":[{"code":"Reference","targetProfile":[
             "http://hl7.org/fhir/StructureDefinition/Organization|%s"]}]}]}}
        """
            .formatted(release.corePackageVersion(), release.corePackageVersion()));
    return resolvedPackage;
  }

  private static void writeFixedOrganizationNameProfile(
      Path directory, FhirRelease release, String profileName, String fixedName) throws Exception {
    Files.writeString(
        directory.resolve("StructureDefinition-" + profileName + ".json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/%s",
         "version":"1.0.0","name":"%s","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Organization",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Organization",
         "derivation":"constraint","differential":{"element":[
           {"id":"Organization","path":"Organization"},
           {"id":"Organization.name","path":"Organization.name","fixedString":"%s"}]}}
        """
            .formatted(profileName, profileName, release.corePackageVersion(), fixedName));
  }

  private static void writeOrganizationNameProfile(Path directory, FhirRelease release)
      throws Exception {
    Files.writeString(
        directory.resolve("StructureDefinition-OrganizationName.json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/OrganizationName",
         "version":"1.0.0","name":"OrganizationName","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Organization",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Organization",
         "derivation":"constraint","differential":{"element":[
           {"id":"Organization","path":"Organization"},
           {"id":"Organization.name","path":"Organization.name","min":1}]}}
        """
            .formatted(release.corePackageVersion()));
  }

  private static void writePatientOrganizationReferenceProfile(Path directory, FhirRelease release)
      throws Exception {
    Files.writeString(
        directory.resolve("StructureDefinition-PatientOrganizationReference.json"),
        """
        {"resourceType":"StructureDefinition",
         "url":"http://example.org/StructureDefinition/PatientOrganizationReference",
         "version":"1.0.0","name":"PatientOrganizationReference","status":"active",
         "fhirVersion":"%s","kind":"resource","abstract":false,"type":"Patient",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Patient",
         "derivation":"constraint","differential":{"element":[
           {"id":"Patient","path":"Patient","constraint":[
             {"key":"org-name","severity":"error","human":"Managing organization must be Acme",
              "expression":"managingOrganization.resolve().name = 'Acme'","xpath":"true()"}]},
           {"id":"Patient.managingOrganization","path":"Patient.managingOrganization",
            "type":[{"code":"Reference","targetProfile":["%s"]}]}]}}
        """
            .formatted(release.corePackageVersion(), ORGANIZATION_NAME_PROFILE));
  }

  private FhirResource bundleWithOrganizationReference(String reference, boolean includeName) {
    return bundleWithOrganizationReference(reference, includeName, "Acme");
  }

  private FhirResource bundleWithOrganizationReference(
      String reference, boolean includeName, String organizationName) {
    var organization =
        includeName
            ? "\"resourceType\":\"Organization\",\"id\":\"org1\",\"name\":\"%s\""
                .formatted(organizationName)
            : "\"resourceType\":\"Organization\",\"id\":\"org1\"";
    var organizationFullUrl = reference.startsWith("urn:") ? reference : ORGANIZATION_URL;
    return FhirResource.fromJson(
        """
        {"resourceType":"Bundle","type":"collection","entry":[
          {"fullUrl":"%s","resource":{
            "resourceType":"Patient","id":"patient1",
            "meta":{"profile":["%s"]},
            "managingOrganization":{"reference":"%s"}
          }},
          {"fullUrl":"%s","resource":{%s}}
        ]}
        """
            .formatted(
                PATIENT_FULL_URL,
                PATIENT_ORGANIZATION_PROFILE,
                reference,
                organizationFullUrl,
                organization));
  }

  private static void writeProfile(
      Path directory,
      FhirRelease release,
      String name,
      String version,
      String field,
      String constraint)
      throws Exception {
    Files.writeString(
        directory.resolve("StructureDefinition-" + name + "-" + version + ".json"),
        """
        {"resourceType":"StructureDefinition","url":"http://example.org/StructureDefinition/%s",
         "version":"%s","name":"%s","status":"active","fhirVersion":"%s",
         "kind":"resource","abstract":false,"type":"Patient",
         "baseDefinition":"http://hl7.org/fhir/StructureDefinition/Patient","derivation":"constraint",
         "differential":{"element":[{"id":"Patient","path":"Patient"},
           {"id":"Patient.%s","path":"Patient.%s",%s}]}}
        """
            .formatted(
                name, version, name, release.corePackageVersion(), field, field, constraint));
  }

  private static FhirResource nestedResource(boolean xml) {
    if (xml) {
      return FhirResource.fromXml(
          """
          <Bundle xmlns="http://hl7.org/fhir"><type value="collection"/>
            <entry><fullUrl value="urn:uuid:1a50bd8c-bb6d-4c97-9caf-141f970e00fa"/><resource><Parameters><parameter><name value="group"/>
              <part><name value="nested"/><part><name value="bundle"/><resource>
                <Bundle><type value="collection"/><entry><fullUrl value="urn:uuid:2b61ce9d-cc7e-4da8-8db4-2520810f11ab"/><resource><Patient>
                  <meta><profile value="%s"/><profile value="%s"/></meta><active value="false"/>
                </Patient></resource></entry></Bundle>
              </resource></part></part>
            </parameter></Parameters></resource></entry>
            <entry><fullUrl value="urn:uuid:3c72dfae-dd8f-4eb9-9ec5-3631921f22bc"/><resource><Patient><active value="true"/></Patient></resource></entry>
          </Bundle>
          """
              .formatted(PROFILE, GENDER_PROFILE));
    }
    return FhirResource.fromJson(
        """
        {"resourceType":"Bundle","type":"collection","entry":[
          {"fullUrl":"urn:uuid:4d83e0bf-ee90-4fca-8fd6-4742a32033cd","resource":{"resourceType":"Parameters","parameter":[{"name":"group","part":[
            {"name":"nested","part":[{"name":"bundle","resource":{
              "resourceType":"Bundle","type":"collection","entry":[{"fullUrl":"urn:uuid:5e94f1c0-ffa1-40db-90e7-5853b43144de","resource":{
                "resourceType":"Patient","meta":{"profile":["%s","%s"]},"active":false
              }}]
            }}]}
          ]}]}},
          {"fullUrl":"urn:uuid:6fa502d1-00b2-41ec-a1f8-6964c54255ef","resource":{"resourceType":"Patient","active":true}}
        ]}
        """
            .formatted(PROFILE, GENDER_PROFILE));
  }
}

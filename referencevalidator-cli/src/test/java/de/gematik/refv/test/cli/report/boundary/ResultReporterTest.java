/*-
 * #%L
 * referencevalidator-cli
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
package de.gematik.refv.test.cli.report.boundary;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.gematik.refv.cli.report.boundary.ResultReporter;
import de.gematik.refv.cli.report.entity.ValidationReportMetadata;
import de.gematik.refv.cli.report.entity.ValidationReportMetadata.ModuleInfo;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.ContextResult;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.PackageDownloadConfiguration;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.fhir_context.entity.TerminologyConfiguration;
import de.gematik.refv.lib.validation.entity.ValidationOptions;
import de.gematik.refv.lib.validation.entity.ValidationResult;
import java.net.URI;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.NonNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResultReporterTest {
  private final ResultReporter resultReporter = new ResultReporter();

  @Test
  void reportsValidationPackagesInHtmlAndJson(@TempDir Path tempDir) throws Exception {
    final var source = "patient.json";
    final var packagesUsed = List.of("hl7.fhir.r4.core#4.0.1", "example.fhir#1.2.3");
    final var results =
        Map.<String, ContextResult>of(
            source,
            new ValidationResult(
                List.of(
                    createValidSingleMessage(
                        IssueSeverity.INFORMATION, "valid", "Resource is valid", "Patient")),
                packagesUsed));
    final var htmlReport = tempDir.resolve("package-report.html");
    final var jsonReport = tempDir.resolve("package-report.json");
    final var inspectedJsonReport = tempDir.resolve("inspected-package-report.json");

    resultReporter.writeHtmlReport(results, htmlReport, "R4");
    resultReporter.writeJsonReport(results, jsonReport);
    resultReporter.writeJsonReport(results, inspectedJsonReport, Set.of());

    final var htmlContent = Files.readString(htmlReport);
    Assertions.assertTrue(htmlContent.contains("PACKAGES"));
    Assertions.assertTrue(htmlContent.contains("hl7.fhir.r4.core#4.0.1"));
    Assertions.assertTrue(
        new ObjectMapper()
            .readTree(jsonReport.toFile())
            .get(source)
            .get("packagesUsed")
            .toString()
            .contains("example.fhir#1.2.3"));
    Assertions.assertTrue(
        new ObjectMapper()
            .readTree(inspectedJsonReport.toFile())
            .get(source)
            .get("packagesUsed")
            .toString()
            .contains("hl7.fhir.r4.core#4.0.1"));
  }

  @DisplayName("Generating a report with missing/broken information leads to error")
  @Test
  void expertGenerateReportIncompleteWithErrors() {
    Map<String, ContextResult> validationResultMap = new HashMap<>();
    // null map
    Assertions.assertThrows(NullPointerException.class, () -> resultReporter.generateReport(null));
    // empty map
    Assertions.assertThrows(
        IllegalArgumentException.class, () -> resultReporter.generateReport(validationResultMap));
  }

  @DisplayName("Generate a validation report with correct information")
  @Test
  void expertGenerateReportSuccessful() {
    Map<String, ContextResult> validationResultMap = new HashMap<>();
    validationResultMap.put(
        "File1.json",
        createValidSingleResult(
            IssueSeverity.INFORMATION,
            "unknown code",
            "Code is not known, skipping",
            "code.coding.code"));
    validationResultMap.put(
        "File2.json",
        createValidSingleResult(IssueSeverity.ERROR, "parsing error", "Malformed content", ""));
    final var result =
        Assertions.assertDoesNotThrow(() -> resultReporter.generateReport(validationResultMap));
    // Result should be invalid
    Assertions.assertEquals(false, result);
  }

  @DisplayName(
      "Generate a validation report for a single file, where INFORMATION and ERROR Severity Levels"
          + " lead to invalid result")
  @Test
  void expertGenerateSingleReportSuccessfulWithErrorLevel() {
    Map<String, ContextResult> validationResultMap = new HashMap<>();
    validationResultMap.put(
        "File1.json",
        new ValidationResult(
            List.of(
                createValidSingleMessage(
                    IssueSeverity.INFORMATION,
                    "unknown code",
                    "Code is not known, skipping",
                    "code.coding.code"),
                createValidSingleMessage(
                    IssueSeverity.ERROR, "parsing error", "Malformed content", ""))));
    final var result =
        Assertions.assertDoesNotThrow(() -> resultReporter.generateReport(validationResultMap));
    // Result should be invalid
    Assertions.assertEquals(false, result);
  }

  @DisplayName(
      "Generate a validation report for a single file, where INFORMATION and WARNING Severity"
          + " Levels lead to valid result")
  @Test
  void expertGenerateSingleReportSuccessfulWithWarningLevel() {
    Map<String, ContextResult> validationResultMap = new HashMap<>();
    validationResultMap.put(
        "File1.json",
        new ValidationResult(
            List.of(
                createValidSingleMessage(
                    IssueSeverity.INFORMATION,
                    "unknown code",
                    "Code is not known, skipping",
                    "code.coding.code"),
                createValidSingleMessage(
                    IssueSeverity.WARNING,
                    "the reference was incomplete",
                    "Broken reference",
                    "subject.reference"))));
    final var result =
        Assertions.assertDoesNotThrow(() -> resultReporter.generateReport(validationResultMap));
    // Result should be valid
    Assertions.assertEquals(true, result);
  }

  @Test
  void inspectExpectedValidityComparesExpectedAndActualResults() {
    final var invalidSource = "fixtures/InVaLiD/patient.json";
    final var invalidResult =
        Map.<String, ContextResult>of(
            invalidSource,
            createValidSingleResult(
                IssueSeverity.ERROR, "invalid resource", "validation error", "Patient.name"));
    final var validResult =
        Map.<String, ContextResult>of(
            invalidSource,
            createValidSingleResult(
                IssueSeverity.INFORMATION, "resource valid", "validation info", "Patient"));

    Assertions.assertTrue(resultReporter.generateReport(invalidResult, Set.of(invalidSource)));
    Assertions.assertFalse(resultReporter.generateReport(validResult, Set.of(invalidSource)));
    Assertions.assertFalse(resultReporter.generateReport(invalidResult, Set.of()));
  }

  @Test
  void inspectedReportsIncludeExpectedAndActualValidity() throws Exception {
    final var invalidSource = "fixtures/invalid/patient.json";
    final var results =
        Map.<String, ContextResult>of(
            invalidSource,
            createValidSingleResult(
                IssueSeverity.ERROR, "invalid resource", "validation error", "Patient.name"));
    final var expectedInvalidSources = Set.of(invalidSource);
    final var jsonReport = Files.createTempFile("refv-expected-validity", ".json");
    final var htmlReport = Files.createTempFile("refv-expected-validity", ".html");

    resultReporter.writeJsonReport(results, jsonReport, expectedInvalidSources);
    final var jsonEntry = new ObjectMapper().readTree(jsonReport.toFile()).get(invalidSource);
    Assertions.assertEquals("INVALID", jsonEntry.get("expected").asText());
    Assertions.assertEquals("INVALID", jsonEntry.get("actual").asText());
    Assertions.assertTrue(jsonEntry.get("expectationMatched").asBoolean());

    resultReporter.writeHtmlReport(results, htmlReport, "R4", expectedInvalidSources);
    final var htmlContent = Files.readString(htmlReport);
    Assertions.assertTrue(htmlContent.contains("All expectations matched"));
    Assertions.assertTrue(htmlContent.contains("EXPECTED ERROR"));
    Assertions.assertTrue(htmlContent.contains("class=\"message message--expected information\""));
    Assertions.assertTrue(htmlContent.contains(".badge.information"));

    final var validResult =
        Map.<String, ContextResult>of(
            invalidSource,
            createValidSingleResult(
                IssueSeverity.INFORMATION, "resource valid", "validation info", "Patient"));
    resultReporter.writeHtmlReport(validResult, htmlReport, "R4", expectedInvalidSources);
    final var unmatchedHtmlContent = Files.readString(htmlReport);
    Assertions.assertTrue(unmatchedHtmlContent.contains("Expectation mismatch"));
    Assertions.assertTrue(unmatchedHtmlContent.contains("UNEXPECTED VALID"));
    Assertions.assertTrue(unmatchedHtmlContent.contains("class=\"message error\""));
  }

  @Test
  void htmlReportDistinguishesSeverityAndExpectedResults(@TempDir Path tempDir) throws Exception {
    final var expectedInvalidSource = "expected-invalid.json";
    final var results =
        Map.<String, ContextResult>of(
            expectedInvalidSource,
            createValidSingleResult(
                IssueSeverity.ERROR, "expected-error", "Expected failure", "Patient.name"),
            "unexpected-invalid.json",
            new ValidationResult(
                List.of(
                    createValidSingleMessage(IssueSeverity.FATAL, "fatal", "Fatal", "Patient"),
                    createValidSingleMessage(IssueSeverity.ERROR, "error", "Error", "Patient"),
                    createValidSingleMessage(
                        IssueSeverity.WARNING, "warning", "Warning", "Patient"),
                    createValidSingleMessage(
                        IssueSeverity.INFORMATION, "info", "Info", "Patient"))),
            "valid.json",
            createValidSingleResult(
                IssueSeverity.INFORMATION, "success", "Valid resource", "Patient"));
    final var htmlReport = tempDir.resolve("severity-report.html");

    resultReporter.writeHtmlReport(results, htmlReport, "R4", Set.of(expectedInvalidSource));

    final var htmlContent = Files.readString(htmlReport);
    Assertions.assertTrue(htmlContent.contains("Fatal</div>"));
    Assertions.assertTrue(htmlContent.contains("Errors</div>"));
    Assertions.assertTrue(htmlContent.contains("Warnings</div>"));
    Assertions.assertTrue(htmlContent.contains("Information</div>"));
    Assertions.assertTrue(htmlContent.contains("Fatal"));
    Assertions.assertTrue(htmlContent.contains("Error"));
    Assertions.assertTrue(htmlContent.contains("Warning"));
    Assertions.assertTrue(htmlContent.contains("Info"));
    Assertions.assertTrue(htmlContent.contains("Expected failure"));
    Assertions.assertTrue(htmlContent.contains("Success"));
    Assertions.assertTrue(htmlContent.contains("Mismatch"));
    Assertions.assertFalse(htmlContent.contains("✕"));
    Assertions.assertFalse(htmlContent.contains("! Error"));
    Assertions.assertFalse(htmlContent.contains("! Mismatch"));
    Assertions.assertFalse(htmlContent.contains("▲"));
    Assertions.assertFalse(htmlContent.contains("ⓘ"));
    Assertions.assertFalse(htmlContent.contains("◇"));
    Assertions.assertFalse(htmlContent.contains("✓"));
    Assertions.assertTrue(htmlContent.contains("class=\"message message--expected information\""));
  }

  @Test
  void htmlValidationReportShowsModuleMetadata(@TempDir Path tempDir) throws Exception {
    assertReportContainsMetadata(createReportWithSensitiveData(tempDir));
  }

  @Test
  void htmlValidationReportRedactsSecretsAndAbsolutePaths(@TempDir Path tempDir) throws Exception {
    assertReportRedactsSensitiveData(
        createReportWithSensitiveData(tempDir), tempDir.resolve("redacted-report.html"));
  }

  private String createReportWithSensitiveData(Path tempDir) throws Exception {
    final var defaultContext = ContextConfiguration.defaultConfiguration();
    final var context =
        new ContextConfiguration(
            defaultContext.fhirRelease(),
            defaultContext.locale(),
            defaultContext.displayBehavior(),
            new PackageDownloadConfiguration(
                PackageDownloadConfiguration.RemoteDownloadPolicy.ALLOWED,
                Path.of("/srv/private/package-cache")),
            new TerminologyConfiguration(
                TerminologyConfiguration.RemoteLoadingPolicy.ALLOWED,
                URI.create(
                    "https://report-user:report-password@terms.example/fhir?access_token=report-token&api_key=report-api-key&password=url-password&client_secret=url-client-secret&x-api-key=report-x-api-key&session_token=report-session-token&scope=full"),
                Path.of("/srv/private/terminology-cache")),
            defaultContext.validationPolicy());
    final var validationOptions =
        new ValidationOptions(
            null,
            null,
            ValidationOptions.ValidationMessagesFilterStrategy.KEEP_ALL,
            ValidationOptions.ProfileValidityPeriodCheckStrategy.IGNORE,
            List.of(),
            List.of(),
            List.of(),
            List.of());
    final var reportMetadata =
        new ValidationReportMetadata(
            context, validationOptions, "HTML", new ModuleInfo("erp", "1.2.3"));
    final var source = Path.of("/home/madduci/private-fixtures/patient.json");
    final var results =
        Map.<String, ContextResult>of(
            source.toString(),
            createValidSingleResult(
                IssueSeverity.INFORMATION,
                "validation-info",
                "Request failed for /home/private/fixture.json?token=message-secret and"
                    + " file:///opt/private/resource.xml Authorization: Bearer message-bearer;"
                    + " password=message-password; literal %NUM_FATAL%",
                "Patient.name"));
    final var htmlReport = tempDir.resolve("redacted-report.html");

    resultReporter.writeHtmlReport(results, htmlReport, "R4", null, reportMetadata);

    return Files.readString(htmlReport);
  }

  private static void assertReportContainsMetadata(String htmlContent) {
    Assertions.assertTrue(htmlContent.contains("erp v1.2.3"));
    Assertions.assertTrue(htmlContent.contains("package-cache"));
    Assertions.assertTrue(htmlContent.contains("terminology-cache"));
    Assertions.assertTrue(htmlContent.contains("patient.json"));
    Assertions.assertTrue(
        htmlContent.contains(
            "https://[REDACTED]@terms.example/fhir?access_token=[REDACTED]&amp;api_key=[REDACTED]&amp;password=[REDACTED]&amp;client_secret=[REDACTED]&amp;x-api-key=[REDACTED]&amp;session_token=[REDACTED]&amp;scope=full"));
    Assertions.assertTrue(htmlContent.contains("Information</div>"));
    Assertions.assertTrue(htmlContent.contains("literal %NUM_FATAL%"));
    Assertions.assertTrue(
        htmlContent.contains(
            "<div class=\"summary-card infos\">\n            <div class=\"number\">1</div>"));
    Assertions.assertTrue(htmlContent.contains("[REDACTED]"));
  }

  private static void assertReportRedactsSensitiveData(String htmlContent, Path htmlReport) {
    Assertions.assertFalse(htmlContent.contains("/home/madduci/private-fixtures"));
    Assertions.assertFalse(htmlContent.contains("/home/private/fixture.json"));
    Assertions.assertFalse(htmlContent.contains("file:///opt/private/resource.xml"));
    Assertions.assertFalse(htmlContent.contains("/opt/private/resource.xml"));
    Assertions.assertFalse(htmlContent.contains("/srv/private"));
    Assertions.assertFalse(htmlContent.contains(htmlReport.getParent().toString()));
    Assertions.assertFalse(htmlContent.contains("report-user"));
    Assertions.assertFalse(htmlContent.contains("report-password"));
    Assertions.assertFalse(htmlContent.contains("report-token"));
    Assertions.assertFalse(htmlContent.contains("report-api-key"));
    Assertions.assertFalse(htmlContent.contains("url-password"));
    Assertions.assertFalse(htmlContent.contains("url-client-secret"));
    Assertions.assertFalse(htmlContent.contains("report-x-api-key"));
    Assertions.assertFalse(htmlContent.contains("report-session-token"));
    Assertions.assertFalse(htmlContent.contains("message-password"));
    Assertions.assertFalse(htmlContent.contains("message-secret"));
    Assertions.assertFalse(htmlContent.contains("message-bearer"));
  }

  @Test
  void htmlValidationReportIdentifiesCoreDefinitionsWhenNoModuleIsLoaded(@TempDir Path tempDir)
      throws Exception {
    final var context = ContextConfiguration.defaultConfiguration();
    final var validationOptions =
        new ValidationOptions(
            null,
            null,
            ValidationOptions.ValidationMessagesFilterStrategy.KEEP_ALL,
            ValidationOptions.ProfileValidityPeriodCheckStrategy.IGNORE,
            List.of(),
            List.of(),
            List.of(),
            List.of());
    final var reportMetadata =
        new ValidationReportMetadata(context, validationOptions, "HTML", null);
    final var results =
        Map.<String, ContextResult>of(
            "fixtures/patient.json",
            createValidSingleResult(
                IssueSeverity.INFORMATION, "validation-info", "Informational message", "Patient"));
    final var htmlReport = tempDir.resolve("core-report.html");

    resultReporter.writeHtmlReport(results, htmlReport, "R4", null, reportMetadata);

    final var htmlContent = Files.readString(htmlReport);
    Assertions.assertTrue(htmlContent.contains("Core definitions (no external validation module)"));
    Assertions.assertFalse(htmlContent.contains("%CONFIGURATION_SECTIONS%"));
  }

  @Test
  void writeJsonTriggersErrorOnBadInput(@TempDir Path tempDir) throws Exception {
    final var reportPath = Path.of("/tmp/report.json");
    // null values
    final Map<String, ContextResult> nullResults = null;
    Assertions.assertThrows(
        NullPointerException.class, () -> resultReporter.writeJsonReport(nullResults, reportPath));
    // empty values
    final Map<String, ContextResult> emptyResults = Map.of();
    Assertions.assertThrows(
        IllegalArgumentException.class,
        () -> resultReporter.writeJsonReport(emptyResults, reportPath));
    // bad Path - a regular file blocks the creation of the parent directory.
    // The resulting exception differs per OS (AccessDeniedException, FileAlreadyExistsException,
    // FileSystemException with EROFS on the SIP-protected macOS root, ...), so the common
    // superclass FileSystemException is asserted instead of a platform-specific subtype.
    // Note: this check is skipped on Windows, where leading-slash paths resolve to the current
    // drive and behave differently.
    if (!System.getProperty("os.name").toLowerCase().startsWith("win")) {
      final Map<String, ContextResult> validationResultMap =
          Map.of(
              "File1.json",
              createValidSingleResult(
                  IssueSeverity.INFORMATION,
                  "unknown code",
                  "Code is not known, skipping",
                  "code.coding.code"));

      final var blocker = Files.createFile(tempDir.resolve("blocker"));
      final var notExistingReport = blocker.resolve("report.json");
      Assertions.assertThrows(
          FileSystemException.class,
          () -> resultReporter.writeJsonReport(validationResultMap, notExistingReport));
    }
  }

  @Test
  void writeJsonWorksWithGoodArguments() {
    final var tempFilePath =
        Assertions.assertDoesNotThrow(() -> Files.createTempFile("refv-report-test", ".json"));
    tempFilePath.toFile().deleteOnExit();
    final Map<String, ContextResult> validationResultMap = new HashMap<>();
    validationResultMap.put(
        "File1.json",
        new ValidationResult(
            List.of(
                createValidSingleMessage(
                    IssueSeverity.INFORMATION,
                    "unknown code",
                    "Code is not known, skipping",
                    "code.coding.code"),
                createValidSingleMessage(
                    IssueSeverity.WARNING,
                    "the reference was incomplete",
                    "Broken reference",
                    "subject.reference"))));

    Assertions.assertDoesNotThrow(
        () -> resultReporter.writeJsonReport(validationResultMap, tempFilePath));
  }

  private static @NonNull ValidationResult createValidSingleResult(
      IssueSeverity severity, String messageContent, String messageId, String location) {
    return new ValidationResult(
        List.of(createValidSingleMessage(severity, messageContent, messageId, location)));
  }

  private static @NonNull ResultMessage createValidSingleMessage(
      IssueSeverity severity, String messageContent, String messageId, String location) {
    return new ResultMessage(messageContent, messageId, severity);
  }
}

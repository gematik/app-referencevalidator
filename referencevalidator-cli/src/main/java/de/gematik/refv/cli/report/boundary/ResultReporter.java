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
package de.gematik.refv.cli.report.boundary;

import com.fasterxml.jackson.core.util.DefaultPrettyPrinter;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import de.gematik.refv.cli.commands.VersionProvider;
import de.gematik.refv.cli.report.entity.ExpectedValidationResult;
import de.gematik.refv.cli.report.entity.ValidationReportMetadata;
import de.gematik.refv.lib.fhir_context.entity.ContextResult;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** CLI-local report presenter to keep output concerns in the boundary module. */
public class ResultReporter {
  private static final String NOT_CONFIGURED = "Not configured";
  private static final String REDACTED = "[REDACTED]";
  private static final String REDACTED_REPLACEMENT = "$1" + REDACTED;
  private static final String USER_INFO_REPLACEMENT = "$1" + REDACTED + "@";
  private static final String LOCAL_PATH_REDACTED = "[local path]";
  private static final Pattern TEMPLATE_PLACEHOLDER = Pattern.compile("%[A-Z0-9_]+%");
  private static final DateTimeFormatter DISPLAY_DATE_TIME =
      DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss XXX");
  private static final Pattern URI_USER_INFO =
      Pattern.compile("(?i)(\\b[a-z][a-z0-9+.-]*://)[^/@\\s?#]+@");
  private static final Pattern KEY_VALUE_PREFIX =
      Pattern.compile("(?i)(\\b[a-z][a-z0-9_-]*[\"']?\\s*[:=]\\s*)");
  private static final Set<String> SENSITIVE_QUERY_PARAMETER_NAMES =
      Set.of(
          "clientsecret",
          "password",
          "passwd",
          "secret",
          "authorization",
          "credential",
          "signature",
          "key");
  private static final Pattern AUTHORIZATION_VALUE =
      Pattern.compile("(?i)(\\bAuthorization\\s*[:=]\\s*)(?:Bearer|Basic)\\s+[^\\s,;&<>]+");
  private static final Pattern BEARER_TOKEN = Pattern.compile("(?i)(\\bBearer\\s+)[^\\s,;&<>\"']+");
  private static final Pattern FILE_URI = Pattern.compile("(?i)\\bfile:[^\\s<>\"'|]+");
  private static final Pattern UNIX_ABSOLUTE_PATH =
      Pattern.compile("(?<![A-Za-z0-9:/])/[^\t\n\r\f <>\"'|]+");
  private static final Pattern WINDOWS_ABSOLUTE_PATH =
      Pattern.compile("(?<![A-Za-z0-9])[A-Za-z]:[\\\\/][^ \t\n\r\f<>\"'|]+");
  private final Logger log = LoggerFactory.getLogger(ResultReporter.class);
  private final ObjectMapper objectMapper;
  private final long startTime = System.currentTimeMillis();

  public ResultReporter() {
    this.objectMapper = new ObjectMapper();
    this.objectMapper.registerModule(new JavaTimeModule());
    this.objectMapper.enable(SerializationFeature.INDENT_OUTPUT);
    this.objectMapper.setDefaultPrettyPrinter(new DefaultPrettyPrinter());
  }

  public boolean generateReport(@NonNull Map<String, ContextResult> resultMap) {
    return generateReport(resultMap, null);
  }

  public boolean generateReport(
      @NonNull Map<String, ContextResult> resultMap, @Nullable Set<String> expectedInvalidSources) {
    if (Objects.requireNonNull(resultMap, "The result map cannot be empty").isEmpty()) {
      throw new IllegalArgumentException(
          "Could not generate the report: an empty validation result has been supplied");
    }

    long totalErrors = 0;
    long totalWarnings = 0;
    long totalFatalErrors = 0;
    boolean expectationsMatched = true;

    final StringBuilder stringBuilder = new StringBuilder();
    final StringBuilder filesWithErrors = new StringBuilder();

    for (var result : resultMap.entrySet()) {
      if (result.getValue() == null) {
        log.debug("Skipping result for {}", result.getKey());
        continue;
      }
      var messages = result.getValue().messages();
      var counts = countMessages(messages);
      final ExpectedValidationResult expectedResult =
          expectedInvalidSources == null
              ? null
              : expectedValidationResult(
                  result.getKey(),
                  messages,
                  counts,
                  expectedInvalidSources,
                  result.getValue().packagesUsed());
      appendValidationResult(stringBuilder, result.getKey(), messages, counts, expectedResult);
      if (expectedResult != null) {
        expectationsMatched &= expectedResult.expectationMatched();
      }
      appendErrorSourceSummary(filesWithErrors, result.getKey(), counts, expectedResult);
      totalErrors += counts.errors();
      totalFatalErrors += counts.fatalErrors();
      totalWarnings += counts.warnings();
    }

    boolean resultSuccessful =
        expectedInvalidSources == null
            ? totalFatalErrors == 0 && totalErrors == 0
            : expectationsMatched;
    String overallStatus = overallStatus(expectedInvalidSources != null, resultSuccessful);
    stringBuilder
        .append("\n")
        .append(
            String.format(
                "Overall: %s | %d file(s) | %d fatal(s) | %d error(s) | %d warning(s)%n",
                overallStatus, resultMap.size(), totalFatalErrors, totalErrors, totalWarnings));
    if (!filesWithErrors.isEmpty()) {
      stringBuilder.append("Files with errors:").append('\n').append(filesWithErrors);
    }

    log.info("{}", stringBuilder);

    return resultSuccessful;
  }

  private void appendErrorSourceSummary(
      StringBuilder summary,
      String source,
      MessageCounts counts,
      @Nullable ExpectedValidationResult expectedResult) {
    if ((counts.errors() == 0 && counts.fatalErrors() == 0)
        || (expectedResult != null && expectedResult.expectationMatched())) {
      return;
    }
    summary
        .append("  ")
        .append(source)
        .append(
            String.format(" | %d fatal(s) | %d error(s)", counts.fatalErrors(), counts.errors()));
    if (expectedResult != null) {
      summary.append(" | ").append(expectationLabel(expectedResult));
    }
    summary.append('\n');
  }

  public void writeHtmlReport(
      @NonNull Map<String, ContextResult> results,
      @NonNull Path outputPath,
      @NonNull String fhirVersion)
      throws IOException {
    writeHtmlReport(results, outputPath, fhirVersion, null);
  }

  public void writeHtmlReport(
      @NonNull Map<String, ContextResult> results,
      @NonNull Path outputPath,
      @NonNull String fhirVersion,
      @Nullable Set<String> expectedInvalidSources)
      throws IOException {
    writeHtmlReport(results, outputPath, fhirVersion, expectedInvalidSources, null);
  }

  public void writeHtmlReport(
      @NonNull Map<String, ContextResult> results,
      @NonNull Path outputPath,
      @NonNull String fhirVersion,
      @Nullable Set<String> expectedInvalidSources,
      @Nullable ValidationReportMetadata reportMetadata)
      throws IOException {
    final var totalTime = System.currentTimeMillis() - startTime;
    final var htmlTemplate = importHtmlTemplate();
    if (Objects.requireNonNull(results, "The results cannot be null").isEmpty()) {
      throw new IllegalArgumentException(
          "Could not write the report: an empty validation result has been supplied");
    }
    if (outputPath.getParent() != null) {
      Files.createDirectories(outputPath.getParent());
    }

    long totalAll = 0;
    long totalErrors = 0;
    long totalWarnings = 0;
    long totalFatalErrors = 0;
    long totalInformation = 0;
    boolean expectationsMatched = true;

    final StringBuilder messageCardsBuilder = new StringBuilder();
    for (var result : results.entrySet()) {
      if (Objects.isNull(result.getValue())) {
        log.debug("Skipping result for {}", result.getKey());
        continue;
      }
      final boolean expectedInvalid =
          expectedInvalidSources != null && expectedInvalidSources.contains(result.getKey());
      var counts =
          appendHtmlMessages(
              messageCardsBuilder,
              result.getKey(),
              result.getValue().messages(),
              result.getValue().packagesUsed(),
              expectedInvalid);
      if (expectedInvalidSources != null) {
        final var expectedResult =
            expectedValidationResult(
                result.getKey(),
                result.getValue().messages(),
                counts,
                expectedInvalidSources,
                result.getValue().packagesUsed());
        messageCardsBuilder.append(generateExpectedResultEntry(result.getKey(), expectedResult));
        expectationsMatched &= expectedResult.expectationMatched();
      }
      totalAll += counts.total();
      totalErrors += counts.errors();
      totalFatalErrors += counts.fatalErrors();
      totalWarnings += counts.warnings();
      totalInformation += counts.information();
    }

    final var totalMinutes = TimeUnit.MILLISECONDS.toMinutes(totalTime);
    final var expectationStatus =
        expectationStatus(expectedInvalidSources != null, expectationsMatched);
    final var resultSuccessful =
        expectedInvalidSources == null
            ? totalFatalErrors == 0 && totalErrors == 0
            : expectationsMatched;
    final var generatedAt = OffsetDateTime.now();
    final var displayGeneratedAt = generatedAt.format(DISPLAY_DATE_TIME);
    final var generatedAtIso = generatedAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    final var totalTimeFormat =
        String.format(
            "%d min, %d sec",
            totalMinutes,
            TimeUnit.MILLISECONDS.toSeconds(totalTime) - TimeUnit.MINUTES.toSeconds(totalMinutes));
    final var configurationSections = renderConfigurationSections(reportMetadata, outputPath);

    final var htmlReport =
        renderTemplate(
            htmlTemplate,
            Map.ofEntries(
                Map.entry("%NUM_FATAL%", String.valueOf(totalFatalErrors)),
                Map.entry("%NUM_ERRORS%", String.valueOf(totalErrors)),
                Map.entry("%NUM_WARNINGS%", String.valueOf(totalWarnings)),
                Map.entry("%NUM_INFORMATION%", String.valueOf(totalInformation)),
                Map.entry("%NUM_TOTAL%", String.valueOf(totalAll)),
                Map.entry("%EXPECTATION_STATUS%", safeHtmlText(expectationStatus)),
                Map.entry(
                    "%OVERALL_STATUS%",
                    safeHtmlText(overallStatus(expectedInvalidSources != null, resultSuccessful))),
                Map.entry("%OVERALL_STATUS_CLASS%", resultSuccessful ? "success" : "failure"),
                Map.entry("%VALIDATION_MODULE%", safeHtmlText(moduleDisplay(reportMetadata))),
                Map.entry("%FHIR_VERSION%", safeHtmlText(fhirVersion)),
                Map.entry("%EXECUTION_TIME%", safeHtmlText(totalTimeFormat)),
                Map.entry("%APPLICATION_VERSION%", safeHtmlText(VersionProvider.PROJECT_VERSION)),
                Map.entry("%GENERATED%", safeHtmlText(displayGeneratedAt)),
                Map.entry("%GENERATED_DATETIME%", safeHtmlText(generatedAtIso)),
                Map.entry("%CONFIGURATION_SECTIONS%", configurationSections),
                Map.entry("%MESSAGE_ROWS%", messageCardsBuilder.toString())));

    try (OutputStream os = new FileOutputStream(outputPath.toString())) {
      os.write(htmlReport.getBytes(StandardCharsets.UTF_8));
      log.info("HTML report written to: {}", outputPath.toUri());
    }
  }

  private MessageCounts countMessages(Iterable<ResultMessage> messages) {
    long total = 0;
    long errors = 0;
    long fatalErrors = 0;
    long warnings = 0;
    long information = 0;
    for (var message : messages) {
      total++;
      if (IssueSeverity.ERROR.equals(message.severity())) {
        errors++;
      }
      if (IssueSeverity.FATAL.equals(message.severity())) {
        fatalErrors++;
      }
      if (IssueSeverity.WARNING.equals(message.severity())) {
        warnings++;
      }
      if (IssueSeverity.INFORMATION.equals(message.severity())) {
        information++;
      }
    }
    return new MessageCounts(total, errors, fatalErrors, warnings, information);
  }

  private static String moduleDisplay(@Nullable ValidationReportMetadata reportMetadata) {
    if (reportMetadata == null) {
      return "Not applicable for this report";
    }
    if (reportMetadata.module() == null) {
      return "Core definitions (no external validation module)";
    }
    return "%s v%s".formatted(reportMetadata.module().name(), reportMetadata.module().version());
  }

  private static String renderTemplate(String template, Map<String, String> replacements) {
    final var messageRows = replacements.get("%MESSAGE_ROWS%");
    final var configurationSections = replacements.get("%CONFIGURATION_SECTIONS%");
    final var matcher = TEMPLATE_PLACEHOLDER.matcher(template);
    final var builder =
        new StringBuilder(
            template.length() + messageRows.length() + configurationSections.length());
    while (matcher.find()) {
      final var replacement = replacements.get(matcher.group());
      if (replacement == null) {
        throw new IllegalStateException(
            "No value supplied for report template placeholder " + matcher.group());
      }
      matcher.appendReplacement(builder, Matcher.quoteReplacement(replacement));
    }
    matcher.appendTail(builder);
    return builder.toString();
  }

  private static String renderConfigurationSections(
      @Nullable ValidationReportMetadata reportMetadata, Path outputPath) {
    if (reportMetadata == null) {
      return "<p class=\"muted\">Configuration details are not available for this report.</p>";
    }

    final var context = reportMetadata.context();
    final var options = reportMetadata.validationOptions();
    final var builder = new StringBuilder(2048);

    appendConfigurationSection(builder, "FHIR context");
    appendConfigurationItem(builder, "FHIR version", context.fhirRelease().alias());
    appendConfigurationItem(builder, "Validation message locale", context.locale());
    appendConfigurationItem(
        builder, "Validation level", context.validationPolicy().validationLevelPolicy().name());
    appendConfigurationItem(
        builder,
        "Unknown CodeSystems",
        context.validationPolicy().unknownCodeSystemsPolicy().name());
    appendConfigurationItem(
        builder,
        "Example CodeSystem usage",
        context.validationPolicy().exampleCodeSystemsUsagePolicy().name());
    appendConfigurationItem(
        builder, "Example URL usage", context.validationPolicy().exampleUrlsUsagePolicy().name());
    appendConfigurationItem(
        builder,
        "Example REST references",
        context.validationPolicy().exampleRestReferencesPolicy().name());
    appendConfigurationItem(
        builder, "Recursive validation", context.validationPolicy().recursiveModePolicy().name());
    appendConfigurationItem(
        builder, "Any extensions", context.validationPolicy().anyExtensionPolicy().name());
    appendConfigurationItem(
        builder,
        "Best-practice messages",
        context.displayBehavior().displayBestPracticeMessageLevel().name());
    appendConfigurationItem(
        builder, "Warnings", context.displayBehavior().displayWarnings().name());
    appendConfigurationItem(
        builder,
        "Messages from references",
        context.displayBehavior().displayMessagesFromReferences().name());
    appendConfigurationItem(
        builder, "Message IDs", context.displayBehavior().displayMessageIds().name());
    appendConfigurationItem(
        builder,
        "Invariants in messages",
        context.displayBehavior().displayInvariantsInMessage().name());
    appendConfigurationItem(
        builder,
        "Non-Must-Support hints",
        context.displayBehavior().displayHintAboutNonMustSupport().name());
    appendConfigurationItem(
        builder,
        "Extensible binding warnings",
        context.displayBehavior().displayExtensibleBindingsWarnings().name());
    appendConfigurationItem(
        builder, "Remote package loading", context.packageLoading().remoteDownloadPolicy().name());
    appendConfigurationItem(
        builder, "Package cache directory", displayPath(context.packageLoading().cachePath()));
    appendConfigurationItem(
        builder, "Remote terminology loading", context.terminology().remoteLoadingPolicy().name());
    appendConfigurationUrlItem(builder, "Terminology server", context.terminology().serverUri());
    appendConfigurationItem(
        builder,
        "Terminology cache directory",
        context.terminology().cachePath() == null
            ? "Managed temporary cache"
            : displayPath(context.terminology().cachePath()));
    appendConfigurationSectionEnd(builder);

    appendConfigurationSection(builder, "Validation options");
    appendConfigurationItem(
        builder,
        "Profile",
        options.profileToValidate() == null ? "Not restricted" : options.profileToValidate());
    appendConfigurationItem(
        builder,
        "Profile filter",
        options.profileFilterRegex() == null
            ? NOT_CONFIGURED
            : options.profileFilterRegex().pattern());
    appendConfigurationItem(
        builder, "Validation message filter", options.validationMessagesFilterStrategy().name());
    appendConfigurationItem(
        builder,
        "Profile validity period check",
        options.profileValidityPeriodCheckStrategy().name());
    appendConfigurationItem(
        builder, "Message transformations", collectionSize(options.messageTransformations()));
    appendConfigurationItem(
        builder, "Suppression rules", collectionSize(options.suppressionRules()));
    appendConfigurationItem(
        builder, "Ignored CodeSystems", collectionSize(options.ignoredCodeSystems()));
    appendConfigurationItem(
        builder, "Ignored ValueSets", collectionSize(options.ignoredValueSets()));
    appendConfigurationSectionEnd(builder);

    appendConfigurationSection(builder, "Module and report");
    appendConfigurationItem(builder, "Validation module", moduleDisplay(reportMetadata));
    appendConfigurationItem(builder, "Report format", reportMetadata.reportFormat());
    appendConfigurationItem(builder, "Report file", displayPath(outputPath));
    appendConfigurationSectionEnd(builder);

    return builder.toString();
  }

  private static void appendConfigurationSection(StringBuilder builder, String title) {
    builder
        .append("<section class=\"configuration-group\"><h3>")
        .append(safeHtmlText(title))
        .append("</h3><dl>");
  }

  private static void appendConfigurationItem(
      StringBuilder builder, String label, @Nullable Object value) {
    appendConfigurationValue(builder, label, safeHtmlText(Objects.toString(value, NOT_CONFIGURED)));
  }

  private static void appendConfigurationUrlItem(
      StringBuilder builder, String label, @Nullable URI url) {
    final var displayValue = url == null ? NOT_CONFIGURED : redactUrlSecrets(url.toString());
    appendConfigurationValue(builder, label, escapeHtml(displayValue));
  }

  private static String redactUrlSecrets(String value) {
    var redacted = URI_USER_INFO.matcher(value).replaceAll(USER_INFO_REPLACEMENT);
    final int queryStart = redacted.indexOf('?');
    if (queryStart < 0) {
      return redacted;
    }

    final int fragmentStart = redacted.indexOf('#', queryStart);
    final int queryEnd = fragmentStart < 0 ? redacted.length() : fragmentStart;
    return new StringBuilder(redacted.length())
        .append(redacted, 0, queryStart + 1)
        .append(redactQueryParameters(redacted, queryStart + 1, queryEnd))
        .append(redacted, queryEnd, redacted.length())
        .toString();
  }

  private static String redactQueryParameters(String value, int start, int end) {
    final var builder = new StringBuilder(end - start);
    int parameterStart = start;
    for (int index = start; index < end; index++) {
      final char character = value.charAt(index);
      if (character == '&' || character == ';') {
        appendQueryParameter(builder, value, parameterStart, index);
        builder.append(character);
        parameterStart = index + 1;
      }
    }
    appendQueryParameter(builder, value, parameterStart, end);
    return builder.toString();
  }

  private static void appendQueryParameter(
      StringBuilder builder, String value, int start, int end) {
    final int assignment = value.indexOf('=', start);
    if (assignment < 0 || assignment >= end) {
      builder.append(value, start, end);
      return;
    }

    final var name = value.substring(start, assignment);
    if (isSensitiveParameterName(name)) {
      builder.append(name).append('=').append(REDACTED);
      return;
    }
    builder.append(value, start, end);
  }

  private static String redactSensitiveAssignments(String value) {
    final var matcher = KEY_VALUE_PREFIX.matcher(value);
    final var builder = new StringBuilder(value.length());
    int copiedUntil = 0;
    int searchFrom = 0;

    while (matcher.find(searchFrom)) {
      final var assignmentPrefix = matcher.group();
      final var name = assignmentName(assignmentPrefix);
      if (!isSensitiveParameterName(name)) {
        searchFrom = matcher.end();
        continue;
      }

      final int valueStart = matcher.end();
      final int valueEnd = sensitiveValueEnd(value, valueStart);
      builder.append(value, copiedUntil, valueStart).append(REDACTED);
      copiedUntil = valueEnd;
      searchFrom = valueEnd;
    }

    builder.append(value, copiedUntil, value.length());
    return builder.toString();
  }

  private static String assignmentName(String prefix) {
    int nameEnd = 0;
    while (nameEnd < prefix.length() && isParameterNameCharacter(prefix.charAt(nameEnd))) {
      nameEnd++;
    }
    return prefix.substring(0, nameEnd);
  }

  private static boolean isParameterNameCharacter(char character) {
    return Character.isLetterOrDigit(character) || character == '_' || character == '-';
  }

  private static boolean isSensitiveParameterName(String name) {
    final var normalizedName = name.toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
    return normalizedName.contains("token")
        || (normalizedName.contains("api") && normalizedName.contains("key"))
        || SENSITIVE_QUERY_PARAMETER_NAMES.contains(normalizedName);
  }

  private static int sensitiveValueEnd(String value, int valueStart) {
    if (valueStart == value.length()) {
      return valueStart;
    }

    final char quote = value.charAt(valueStart);
    if (quote == '"' || quote == '\'') {
      return quotedValueEnd(value, valueStart, quote);
    }

    return unquotedValueEnd(value, valueStart);
  }

  private static int quotedValueEnd(String value, int valueStart, char quote) {
    int index = valueStart + 1;
    while (index < value.length()) {
      final char character = value.charAt(index);
      if (character == '\\') {
        index += 2;
      } else if (character == quote) {
        return index + 1;
      } else {
        index++;
      }
    }
    return value.length();
  }

  private static int unquotedValueEnd(String value, int valueStart) {
    int valueEnd = valueStart;
    while (valueEnd < value.length() && !isAssignmentValueSeparator(value.charAt(valueEnd))) {
      valueEnd++;
    }
    return valueEnd;
  }

  private static boolean isAssignmentValueSeparator(char character) {
    return Character.isWhitespace(character)
        || character == ','
        || character == ';'
        || character == '&'
        || character == '#'
        || character == '<'
        || character == '>';
  }

  private static String safeHtmlText(String value) {
    var redacted = redactUrlSecrets(value);
    redacted = AUTHORIZATION_VALUE.matcher(redacted).replaceAll(REDACTED_REPLACEMENT);
    redacted = BEARER_TOKEN.matcher(redacted).replaceAll(REDACTED_REPLACEMENT);
    redacted = redactSensitiveAssignments(redacted);
    redacted = FILE_URI.matcher(redacted).replaceAll(LOCAL_PATH_REDACTED);
    redacted = UNIX_ABSOLUTE_PATH.matcher(redacted).replaceAll(LOCAL_PATH_REDACTED);
    redacted = WINDOWS_ABSOLUTE_PATH.matcher(redacted).replaceAll(LOCAL_PATH_REDACTED);
    return escapeHtml(redacted);
  }

  private static void appendConfigurationValue(
      StringBuilder builder, String label, String escapedValue) {
    builder
        .append("<div class=\"configuration-item\"><dt>")
        .append(safeHtmlText(label))
        .append("</dt><dd>")
        .append(escapedValue)
        .append("</dd></div>");
  }

  private static void appendConfigurationSectionEnd(StringBuilder builder) {
    builder.append("</dl></section>");
  }

  private static String collectionSize(@Nullable Collection<?> values) {
    return values == null ? "0" : String.valueOf(values.size());
  }

  private static String displayPath(Path path) {
    final var fileName = path.getFileName();
    return fileName == null ? "Local path hidden" : fileName.toString();
  }

  private static String displaySource(String source) {
    final var sourcePath = Path.of(source).normalize();
    if (!sourcePath.isAbsolute()) {
      return sourcePath.startsWith("..") ? displayPath(sourcePath) : sourcePath.toString();
    }

    final var workingDirectory = Path.of("").toAbsolutePath().normalize();
    if (sourcePath.startsWith(workingDirectory)) {
      return workingDirectory.relativize(sourcePath).toString();
    }
    return displayPath(sourcePath);
  }

  private void appendValidationResult(
      StringBuilder stringBuilder,
      String source,
      Iterable<ResultMessage> messages,
      MessageCounts counts,
      @Nullable ExpectedValidationResult expectedResult) {
    stringBuilder
        .append("\n===================================================\nSource:\t")
        .append(source);
    if (expectedResult == null) {
      stringBuilder
          .append("\nValid:\t")
          .append(
              expectedResultValidity(counts) == ExpectedValidationResult.Validity.VALID
                  ? "YES"
                  : "NO");
    } else {
      stringBuilder
          .append("\nExpected:\t")
          .append(expectedResult.expected())
          .append("\nActual:\t")
          .append(expectedResult.actual())
          .append("\nExpectation:\t")
          .append(expectationLabel(expectedResult));
    }
    stringBuilder.append("\n---------------------------------------------------\n");
    for (var message : messages) {
      stringBuilder.append(
          String.format(
              "  \t%s %s %s%n", message.severity(), message.messageId(), message.messageContent()));
    }
    stringBuilder.append("===================================================");
  }

  private ExpectedValidationResult expectedValidationResult(
      String source,
      java.util.Collection<ResultMessage> messages,
      MessageCounts counts,
      Set<String> expectedInvalidSources,
      java.util.List<String> packagesUsed) {
    final boolean expectedInvalid = expectedInvalidSources.contains(source);
    final boolean actualInvalid = counts.errors() > 0 || counts.fatalErrors() > 0;
    return new ExpectedValidationResult(
        expectedInvalid
            ? ExpectedValidationResult.Validity.INVALID
            : ExpectedValidationResult.Validity.VALID,
        actualInvalid
            ? ExpectedValidationResult.Validity.INVALID
            : ExpectedValidationResult.Validity.VALID,
        expectedInvalid == actualInvalid,
        messages,
        packagesUsed);
  }

  private ExpectedValidationResult.Validity expectedResultValidity(MessageCounts counts) {
    return counts.errors() > 0 || counts.fatalErrors() > 0
        ? ExpectedValidationResult.Validity.INVALID
        : ExpectedValidationResult.Validity.VALID;
  }

  private static String overallStatus(boolean expectationCheckEnabled, boolean resultSuccessful) {
    if (expectationCheckEnabled) {
      return resultSuccessful ? "EXPECTATIONS MET" : "EXPECTATION MISMATCH";
    }
    return resultSuccessful ? "VALID" : "INVALID";
  }

  private static String expectationStatus(boolean expectationCheckEnabled, boolean matched) {
    if (!expectationCheckEnabled) {
      return "Not enabled";
    }
    return matched ? "All expectations matched" : "Expectation mismatch";
  }

  private String expectationLabel(ExpectedValidationResult expectedResult) {
    if (expectedResult.expected() == ExpectedValidationResult.Validity.INVALID) {
      return expectedResult.expectationMatched() ? "EXPECTED ERROR" : "UNEXPECTED VALID";
    }
    return expectedResult.expectationMatched() ? "EXPECTED VALID" : "UNEXPECTED ERROR";
  }

  private String generateExpectedResultEntry(
      String source, ExpectedValidationResult expectedResult) {
    final boolean expectedFailure =
        expectedResult.expectationMatched()
            && expectedResult.expected() == ExpectedValidationResult.Validity.INVALID;
    final boolean expectedSuccess =
        expectedResult.expectationMatched()
            && expectedResult.expected() == ExpectedValidationResult.Validity.VALID;
    final String messageClasses;
    final String badgeClass;
    final String status;
    if (expectedFailure) {
      messageClasses = "message--expected information";
      badgeClass = "expected";
      status = "Expected failure";
    } else if (expectedSuccess) {
      messageClasses = "success information";
      badgeClass = "success";
      status = "Success";
    } else {
      messageClasses = "error";
      badgeClass = "error";
      status = "Mismatch";
    }
    return String.format(
        """
        <div class="message %s">
            <div class="message-header">
                <span class="badge %s">%s</span>
                <span class="message-id">EXPECTATION</span>
                <span class="message-content">%s: expected %s, actual %s (%s)</span>
            </div>
        </div>
        """,
        messageClasses,
        badgeClass,
        safeHtmlText(status),
        safeHtmlText(displaySource(source)),
        safeHtmlText(expectedResult.expected().name()),
        safeHtmlText(expectedResult.actual().name()),
        safeHtmlText(expectationLabel(expectedResult)));
  }

  private MessageCounts appendHtmlMessages(
      StringBuilder messageCardsBuilder,
      String source,
      Iterable<ResultMessage> messages,
      java.util.List<String> packagesUsed,
      boolean expectedInvalid) {
    long total = 0;
    long errors = 0;
    long fatalErrors = 0;
    long warnings = 0;
    long information = 0;
    if (!packagesUsed.isEmpty()) {
      messageCardsBuilder.append(generatePackagesUsedEntry(source, packagesUsed));
    }
    for (var message : messages) {
      total++;
      if (IssueSeverity.FATAL.equals(message.severity())) {
        fatalErrors++;
      }
      if (IssueSeverity.ERROR.equals(message.severity())) {
        errors++;
      }
      if (IssueSeverity.WARNING.equals(message.severity())) {
        warnings++;
      }
      if (IssueSeverity.INFORMATION.equals(message.severity())) {
        information++;
      }
      messageCardsBuilder.append(generateSingleMessageEntry(source, message, expectedInvalid));
    }
    return new MessageCounts(total, errors, fatalErrors, warnings, information);
  }

  private String generatePackagesUsedEntry(String source, java.util.List<String> packagesUsed) {
    return """
    <div class="message information">
        <div class="message-header">
            <span class="badge information">Packages</span>
            <span class="message-id">PACKAGES</span>
            <span class="message-content">%s : %s</span>
        </div>
    </div>
    """
        .formatted(
            safeHtmlText(displaySource(source)), safeHtmlText(String.join(", ", packagesUsed)));
  }

  private @NonNull String generateSingleMessageEntry(
      @NonNull String fileName, @NonNull ResultMessage message, boolean expectedInvalid) {
    final var severityCode = message.severity();
    final boolean expectedError =
        expectedInvalid
            && (IssueSeverity.ERROR.equals(severityCode)
                || IssueSeverity.FATAL.equals(severityCode));
    final var messageClass =
        expectedError ? "message--expected information" : severityCode.getCode();
    final var badgeClass = expectedError ? "expected" : severityCode.getCode();
    final var displayLabel =
        expectedError
            ? "Expected failure"
            : switch (severityCode) {
              case FATAL -> "Fatal";
              case ERROR -> "Error";
              case WARNING -> "Warning";
              case INFORMATION -> "Info";
              default -> severityCode.name();
            };
    return String.format(
        """
        <div class="message %s">
                    <div class="message-header">
                        <span class="badge %s">
                            %s
                        </span>
                        <span class="message-id">
                            %s
                        </span>
                        <span class="message-content">
                            %s : %s
                        </span>
                    </div>
                </div>
               \s\
        """,
        messageClass,
        badgeClass,
        safeHtmlText(displayLabel),
        safeHtmlText(message.messageId()),
        safeHtmlText(displaySource(fileName)),
        safeHtmlText(message.messageContent()));
  }

  public void writeJsonReport(@NonNull Map<String, ContextResult> results, @NonNull Path outputPath)
      throws IOException {
    writeJsonReport(results, outputPath, null);
  }

  public void writeJsonReport(
      @NonNull Map<String, ContextResult> results,
      @NonNull Path outputPath,
      @Nullable Set<String> expectedInvalidSources)
      throws IOException {
    if (Objects.requireNonNull(results, "The results cannot be null").isEmpty()) {
      throw new IllegalArgumentException(
          "Could not write the report: an empty validation result has been supplied");
    }
    if (outputPath.getParent() != null) {
      Files.createDirectories(outputPath.getParent());
    }
    if (expectedInvalidSources == null) {
      objectMapper.writeValue(outputPath.toFile(), results);
    } else {
      final Map<String, ExpectedValidationResult> expectedResults = new HashMap<>();
      for (var result : results.entrySet()) {
        if (result.getValue() == null) {
          expectedResults.put(result.getKey(), null);
          continue;
        }
        final var messages = result.getValue().messages();
        expectedResults.put(
            result.getKey(),
            expectedValidationResult(
                result.getKey(),
                messages,
                countMessages(messages),
                expectedInvalidSources,
                result.getValue().packagesUsed()));
      }
      objectMapper.writeValue(outputPath.toFile(), expectedResults);
    }
    log.info("JSON report written to: {}", outputPath.toUri());
  }

  private @NonNull String importHtmlTemplate() throws IOException {
    try (InputStream templateInputStream =
        getClass().getResourceAsStream("/report/template.html")) {
      if (Objects.isNull(templateInputStream)) {
        throw new IllegalStateException("Template not loaded or missing");
      }

      return new String(templateInputStream.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static String escapeHtml(String value) {
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
  }

  private record MessageCounts(
      long total, long errors, long fatalErrors, long warnings, long information) {}
}

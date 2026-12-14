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
package de.gematik.refv.cli.commands.boundary;

import de.gematik.refv.cli.BaseCommand;
import de.gematik.refv.cli.commands.VersionProvider;
import de.gematik.refv.cli.commands.entity.ContextArguments;
import de.gematik.refv.cli.commands.entity.ReportArguments;
import de.gematik.refv.cli.commands.entity.TerminologyArguments;
import de.gematik.refv.cli.commands.entity.ValidationArguments;
import de.gematik.refv.cli.commands.entity.ValidationModuleArguments;
import de.gematik.refv.cli.config.boundary.ConfigLoader;
import de.gematik.refv.cli.config.entity.ValidationCliConfig;
import de.gematik.refv.cli.report.boundary.ResultJournal;
import de.gematik.refv.cli.report.boundary.ResultReporter;
import de.gematik.refv.cli.report.entity.ValidationReportMetadata;
import de.gematik.refv.lib.exceptions.InitializationException;
import de.gematik.refv.lib.exceptions.LoadModuleException;
import de.gematik.refv.lib.exceptions.ParsingException;
import de.gematik.refv.lib.exceptions.UnsupportedFileTypeException;
import de.gematik.refv.lib.fhir_context.boundary.BatchValidationContextProvider;
import de.gematik.refv.lib.fhir_context.boundary.ContextProvider;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.ContextResult;
import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.fhir_context.entity.ModuleProfilePolicy;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.fhir_context.entity.ValidationModuleIndex;
import de.gematik.refv.lib.fhir_context.entity.ValidationPolicyConfiguration;
import de.gematik.refv.lib.package_resolver.boundary.PackageResolverFactory;
import de.gematik.refv.lib.package_resolver.entity.LocalArchive;
import de.gematik.refv.lib.validation.boundary.ValidationPackageSelector;
import de.gematik.refv.lib.validation.boundary.Validator;
import de.gematik.refv.lib.validation.boundary.ValidatorFactory;
import de.gematik.refv.lib.validation.entity.FhirResource;
import de.gematik.refv.lib.validation.entity.JsonFhirResource;
import de.gematik.refv.lib.validation.entity.ValidationOptions;
import de.gematik.refv.lib.validation.entity.ValidationRequest;
import de.gematik.refv.lib.validation.entity.ValidationResult;
import de.gematik.refv.lib.validation.entity.XmlFhirResource;
import de.gematik.refv.lib.valmodule.boundary.ModuleLoader;
import de.gematik.refv.lib.valmodule.entity.ValidationModule;
import de.gematik.refv.valmodule.api.entity.MessageTransformation;
import de.gematik.refv.valmodule.api.entity.SuppressionRule;
import de.gematik.refv.valmodule.api.entity.ValidationModuleManifest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine;

/** Entrypoint Command for the validation of FHIR Resources. */
@CommandLine.Command(
    name = FhirValidatorCommand.COMMAND_NAME,
    mixinStandardHelpOptions = true,
    version = VersionProvider.PROJECT_VERSION,
    description =
        """

        Validates a list of comma-separated Files, using available plugins on the class path, with or without an external terminology server.
        """)
public class FhirValidatorCommand extends BaseCommand {
  private static final Logger log = LoggerFactory.getLogger(FhirValidatorCommand.class);
  // keeps the time of execution
  private final ResultReporter reporter = new ResultReporter();
  public static final String COMMAND_NAME = "validate";

  @CommandLine.Parameters(
      paramLabel = "FILE",
      description = "FHIR resource file(s)",
      arity = "0..*")
  private List<String> sources = new ArrayList<>();

  @CommandLine.Option(
      names = {"-c", "--config"},
      description = "Path to YAML configuration file")
  private String configPath;

  @CommandLine.Option(
      names = {"--modules-folder"},
      description = "Folder containing Validation Modules as JAR files")
  private Path modulesDir;

  @CommandLine.Option(
      names = {"--module-name"},
      description = "The Validation Module to use")
  private String moduleName;

  @CommandLine.Option(
      names = {"-j", "--json"},
      description = "Write the logs and the reports as JSON",
      defaultValue = "false")
  private boolean shouldUseJson;

  @CommandLine.Option(
      names = {"-r", "--report"},
      description = "Write validation report to a specified file path",
      defaultValue = "output.html")
  private Path reportFilePath;

  @CommandLine.Option(
      names = "--inspect-expected-validity",
      description =
          "Expect paths containing 'invalid' (case-insensitive) to have validation errors")
  private boolean shouldInspectExpectedValidity;

  @CommandLine.Option(
      names = {"--use-terminology-server"},
      description =
          "Allows the usage of a terminology server for expanding ValueSets before validation")
  private boolean shouldUseTerminologyServer;

  @CommandLine.Option(
      names = {"-f", "--fhir-version"},
      description = "FHIR Version to validate against (e.g. R4, R5, etc. - Defaults to R4)",
      defaultValue = "R4")
  private String fhirVersion;

  @CommandLine.Option(
      names = {"-t", "--terminology-server"},
      description = "URL of the Terminology Service to be used for fetching resources")
  private String terminologyServer;

  @CommandLine.Option(
      names = {"--allow-example-urls"},
      description =
          "Specifies if a FHIR resource can have examples URLs (e.g. http://example.org/CodeSystem/123) that are not resolvable, and should be ignored for validation purposes")
  private boolean shouldAllowExampleUrls;

  @CommandLine.Option(
      names = {"--parallel-threads"},
      description = "Maximum number of validations running concurrently (1-32)",
      defaultValue = "5")
  private int parallelThreads;

  @CommandLine.Option(
      names = "--max-input-files",
      description = "Maximum number of FHIR resources accepted in one batch",
      defaultValue = "1000")
  private int maximumInputFiles;

  @CommandLine.Option(
      names = "--max-file-bytes",
      description = "Maximum size of an individual FHIR resource in bytes",
      defaultValue = "52428800")
  private long maximumFileBytes;

  @CommandLine.Option(
      names = "--max-total-bytes",
      description = "Maximum combined size of FHIR resources in bytes",
      defaultValue = "524288000")
  private long maximumTotalBytes;

  @CommandLine.Option(
      names = "--max-directory-depth",
      description = "Maximum number of nested directories below each input directory",
      defaultValue = "32")
  private int maximumDirectoryDepth;

  @CommandLine.Option(
      names = {"-p", "--profile"},
      description = "Canonical url of a profile to validate against")
  private String profileToUse;

  @CommandLine.Option(
      names = {"--implementation-guide"},
      description = "Implementation Guide to use for validating, if available")
  private String implementationGuideToUse;

  @CommandLine.Option(
      names = {"-v", "--verbose"},
      description = "Print additional INFORMATION/WARNING validation messages")
  private boolean shouldPrintExtraMessages;

  @CommandLine.Option(
      names = {"--skip-validity-period-checks"},
      description = "Disables the pre-configured validity periods for given profiles",
      defaultValue = "false")
  private boolean shouldSkipValidityPeriodChecks;

  @CommandLine.Option(
      names = {"--online-mode"},
      description = "Enables the download of remote dependencies",
      defaultValue = "false",
      required = true)
  private boolean shouldRunInOnlineMode;

  @CommandLine.Option(
      names = {"--locale"},
      description = "The Language to be used for the Validation Messages (e.g. de, en-GB or en-US)",
      defaultValue = "de")
  private String locale;

  public FhirValidatorCommand() {
    super();
  }

  @Override
  public Integer call() {
    try {
      super.call();

      final var configLoader = new ConfigLoader();
      final var cliConfig =
          configPath != null
              ? configLoader.loadValidationConfigFromPath(Path.of(configPath))
              : configLoader.fromValidationArguments(
                  new ValidationArguments(
                      new ValidationModuleArguments(modulesDir, moduleName),
                      new ContextArguments(
                          fhirVersion,
                          locale,
                          null,
                          new TerminologyArguments(shouldUseTerminologyServer, terminologyServer),
                          shouldPrintExtraMessages,
                          shouldAllowExampleUrls,
                          shouldRunInOnlineMode),
                      profileToUse,
                      shouldSkipValidityPeriodChecks,
                      new ReportArguments(reportFilePath, shouldUseJson)));

      if (cliConfig == null) {
        throw new InitializationException("Failed to load the User configuration");
      }

      if (parallelThreads < 1
          || parallelThreads > BoundedValidationExecutor.MAX_IN_FLIGHT_VALIDATIONS) {
        throw new InitializationException(
            "--parallel-threads must be between 1 and "
                + BoundedValidationExecutor.MAX_IN_FLIGHT_VALIDATIONS);
      }
      final var inputLimits =
          new ValidationInputCollector.Limits(
              maximumInputFiles, maximumFileBytes, maximumTotalBytes, maximumDirectoryDepth);

      log.debug("User configuration loaded successfully");

      final var validationSetup = configureValidation(cliConfig);
      final var validationSources = getFilesForValidation(sources, inputLimits);
      final Set<String> expectedInvalidSources =
          shouldInspectExpectedValidity
              ? validationSources.stream()
                  .filter(source ->
                      source.path().toString().toLowerCase(Locale.ROOT).contains("invalid"))
                  .map(source -> source.path().toString())
                  .collect(Collectors.toUnmodifiableSet())
              : null;
      final Map<String, ContextResult> resultMap = new HashMap<>();
      final var sourcePaths =
          validationSources.stream().map(source -> source.path().toString()).toList();

      try (var journal = ResultJournal.open(ResultJournal.pathFor(cliConfig.report().filePath()))) {
        final var pendingSources = resumeFromJournal(journal, validationSources, resultMap);
        if (!pendingSources.isEmpty()) {
          preloadCache(cliConfig.context(), validationSetup.validationModule().orElse(null));
          log.info("Loading {} files for the validation", pendingSources.size());
          try (var batchContexts =
              BatchValidationContextProvider.defaultProvider(
                  ContextProvider.defaultProvider(),
                  validationSetup.contextConfiguration(),
                  parallelThreads)) {
            validateSources(
                pendingSources,
                validationSources.size() == 1,
                validationSetup,
                batchContexts,
                resultMap,
                journal);
          }
        }

        final boolean overallValid =
            writeReports(cliConfig, validationSetup, resultMap, expectedInvalidSources);
        if (journal.coversAll(sourcePaths)) {
          journal.delete();
        } else {
          log.warn(
              "Not all files were validated, partial results are kept in {} and will be resumed"
                  + " on the next run",
              journal.path());
        }
        return overallValid ? 0 : 1;
      }
    } catch (Exception e) {
      log.error("FHIR Validation failed with error: {}", formatErrorMessage(e));
      log.debug("Stack trace:", e);
      return 1;
    }
  }

  private List<ValidationInputCollector.ValidationInput> resumeFromJournal(
      ResultJournal journal,
      List<ValidationInputCollector.ValidationInput> validationSources,
      Map<String, ContextResult> resultMap) {
    final var resumedResults = journal.resumedResults();
    final var pendingSources = new ArrayList<ValidationInputCollector.ValidationInput>();
    for (var source : validationSources) {
      final var sourceKey = source.path().toString();
      final var resumedResult = resumedResults.get(sourceKey);
      if (resumedResult == null) {
        pendingSources.add(source);
      } else {
        resultMap.put(sourceKey, resumedResult);
      }
    }
    if (!resultMap.isEmpty()) {
      log.info(
          "Resuming from {}: {} of {} files were already validated (delete the file to start"
              + " over)",
          journal.path(),
          resultMap.size(),
          validationSources.size());
    }
    return pendingSources;
  }

  private boolean writeReports(
      ValidationCliConfig cliConfig,
      ValidationSetup validationSetup,
      Map<String, ContextResult> resultMap,
      @Nullable Set<String> expectedInvalidSources)
      throws IOException {
    final boolean overallValid = reporter.generateReport(resultMap, expectedInvalidSources);
    if (shouldUseJson) {
      reporter.writeJsonReport(resultMap, cliConfig.report().filePath(), expectedInvalidSources);
    } else {
      final var moduleInfo =
          validationSetup
              .validationModule()
              .map(module ->
                  new ValidationReportMetadata.ModuleInfo(
                      module.configuration().name(), module.configuration().version()))
              .orElse(null);
      final var reportMetadata =
          new ValidationReportMetadata(
              validationSetup.contextConfiguration(),
              validationSetup.cliConfig().validationOptions(),
              validationSetup.cliConfig().report().format().name(),
              moduleInfo);
      reporter.writeHtmlReport(
          resultMap,
          cliConfig.report().filePath(),
          cliConfig.context().fhirRelease().corePackageVersion(),
          expectedInvalidSources,
          reportMetadata);
    }
    return overallValid;
  }

  private ValidationSetup configureValidation(ValidationCliConfig cliConfig)
      throws LoadModuleException {
    final var module = cliConfig.module();
    if (module == null) {
      log.info("No explicit module selected, using core definitions");
      return new ValidationSetup(
          cliConfig.context(), new ValidationPackageSelector(), Optional.empty(), cliConfig);
    }

    log.info("Attempting to load module '{}'...", module.name());
    final var validationModule =
        ModuleLoader.defaultLoader().forValidation(module.directory(), module.name());
    if (validationModule.isEmpty()) {
      throw new LoadModuleException(
          "No validation module named '%s' was found in '%s'. Check that the folder contains the"
                  .formatted(module.name(), module.directory())
              + " module JAR and its manifest.");
    }

    final var validationModuleIndex = new ValidationModuleIndex(validationModule.get());
    final var moduleCliConfig =
        new ValidationCliConfig(
            cliConfig.context(),
            module,
            withValidationModuleOptions(
                cliConfig.validationOptions(),
                validationModuleIndex.getValidationModuleConfiguration()),
            cliConfig.report());
    return new ValidationSetup(
        withModuleValidation(cliConfig.context(), validationModuleIndex),
        new ValidationPackageSelector(validationModuleIndex),
        validationModule,
        moduleCliConfig);
  }

  private void validateSources(
      List<ValidationInputCollector.ValidationInput> validationSources,
      boolean singleSourceRun,
      ValidationSetup validationSetup,
      BatchValidationContextProvider batchContexts,
      Map<String, ContextResult> resultMap,
      ResultJournal journal) {
    if (singleSourceRun) {
      final var source = validationSources.getFirst();
      final var result =
          validateSingle(
              source,
              validationSetup.cliConfig(),
              validationSetup.packageSelector(),
              batchContexts);
      journal.append(source.path().toString(), result);
      final var sourceKey =
          shouldInspectExpectedValidity ? source.path().toString() : validationSources.toString();
      resultMap.put(sourceKey, result);
      return;
    }

    validateConcurrently(
        validationSources,
        validationSetup.packageSelector(),
        validationSetup.cliConfig(),
        batchContexts,
        entry -> {
          journal.append(entry.getKey(), entry.getValue());
          resultMap.put(entry.getKey(), entry.getValue());
        },
        resultMap);
  }

  private ValidationResult validateSingle(
      ValidationInputCollector.ValidationInput validationSource,
      ValidationCliConfig cliConfig,
      ValidationPackageSelector validationPackageSelector,
      BatchValidationContextProvider batchContexts) {
    try {
      final FhirResource resource = createResource(validationSource);
      final var packageSelection =
          detectPackagesToLoad(cliConfig, validationPackageSelector, resource);
      logSelectedTransformations(validationSource.path(), packageSelection);
      final var validationRequest = createRequest(resource);
      try (var lease = batchContexts.acquire(packageSelection.packages());
          var context = lease.newIsolatedContext()) {
        final var validator = ValidatorFactory.withValidationContext(context);
        logSelectedPackages(validationSource.path(), packageSelection);
        log.info("Starting the validation of {}", validationSource.path());
        final var result =
            validator.validate(
                validationRequest,
                withPackageGroupTransformations(
                    cliConfig
                        .validationOptions()
                        .withSelectedPackageGroup(packageSelection.packageGroup().orElse(null)),
                    packageSelection.messageTransformations()));
        return new ValidationResult(result.messages(), packageSelection.packages());
      }
    } catch (UnsupportedFileTypeException e) {
      return new ValidationResult(
          List.of(
              ResultMessage.fromMessage(
                  IssueSeverity.INFORMATION, messageIdFor(e).getCode(), describeError(e))));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return validationError(validationSource, e).getValue();
    } catch (Exception e) {
      return validationError(validationSource, e).getValue();
    }
  }

  /**
   * Validates all sources concurrently using Virtual Threads.
   *
   * <p>Each virtual thread receives its own isolated {@link Validator} clone, removing the need for
   * synchronization across threads, if the package set to load is different.
   */
  private void validateConcurrently(
      List<ValidationInputCollector.ValidationInput> sourcesToValidate,
      @NonNull ValidationPackageSelector validationPackageSelector,
      @NonNull ValidationCliConfig validationCliConfig,
      @NonNull BatchValidationContextProvider batchContexts,
      @NonNull Consumer<Map.Entry<String, ValidationResult>> onValidated,
      @NonNull Map<String, ContextResult> resultMap) {
    var tasks =
        sourcesToValidate.stream()
            .map(source ->
                validationTask(
                    source, validationPackageSelector, validationCliConfig, batchContexts))
            .toList();
    collectConcurrentResults(tasks, onValidated, resultMap);
  }

  private Callable<Map.Entry<String, ValidationResult>> validationTask(
      ValidationInputCollector.ValidationInput source,
      ValidationPackageSelector validationPackageSelector,
      ValidationCliConfig validationCliConfig,
      BatchValidationContextProvider batchContexts) {
    return () ->
        validateSourceConcurrently(
            source, validationPackageSelector, validationCliConfig, batchContexts);
  }

  private Map.Entry<String, ValidationResult> validateSourceConcurrently(
      ValidationInputCollector.ValidationInput source,
      ValidationPackageSelector validationPackageSelector,
      ValidationCliConfig validationCliConfig,
      BatchValidationContextProvider batchContexts) {
    try {
      final var resource = createResource(source);
      final var packageSelection =
          detectPackagesToLoad(validationCliConfig, validationPackageSelector, resource);
      logSelectedTransformations(source.path(), packageSelection);
      final ValidationRequest validationRequest = createRequest(resource);
      try (var lease = batchContexts.acquire(packageSelection.packages());
          var context = lease.newIsolatedContext()) {
        final var validator = ValidatorFactory.withValidationContext(context);
        logSelectedPackages(source.path(), packageSelection);
        log.info("Validating '{}'", source.path());
        final var result =
            validator.validate(
                validationRequest,
                withPackageGroupTransformations(
                    validationCliConfig
                        .validationOptions()
                        .withSelectedPackageGroup(packageSelection.packageGroup().orElse(null)),
                    packageSelection.messageTransformations()));
        return Map.entry(
            source.path().toString(),
            new ValidationResult(result.messages(), packageSelection.packages()));
      }
    } catch (UnsupportedFileTypeException e) {
      return Map.entry(
          source.path().toString(),
          new ValidationResult(
              List.of(
                  ResultMessage.fromMessage(
                      IssueSeverity.INFORMATION, messageIdFor(e).getCode(), describeError(e)))));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return validationError(source, e);
    } catch (Exception e) {
      return validationError(source, e);
    }
  }

  /**
   * Streams each result to {@code onValidated} as soon as it is available. If the batch aborts,
   * results delivered so far are kept and a {@code PROCESS} error entry is added.
   */
  private void collectConcurrentResults(
      List<Callable<Map.Entry<String, ValidationResult>>> tasks,
      Consumer<Map.Entry<String, ValidationResult>> onValidated,
      Map<String, ContextResult> resultMap) {
    try {
      BoundedValidationExecutor.runAll(tasks, parallelThreads, onValidated);
    } catch (ExecutionException | InterruptedException e) {
      if (e instanceof InterruptedException) {
        Thread.currentThread().interrupt();
      }
      resultMap.put(
          "PROCESS",
          new ValidationResult(
              List.of(
                  ResultMessage.fromMessage(
                      IssueSeverity.ERROR,
                      messageIdFor(e.getCause() == null ? e : e.getCause()).getCode(),
                      "Failed to perform the validation: " + describeError(e)))));
    }
  }

  private Map.Entry<String, ValidationResult> validationError(
      ValidationInputCollector.ValidationInput source, Exception exception) {
    return Map.entry(
        source.path().toString(),
        new ValidationResult(
            List.of(
                ResultMessage.fromMessage(
                    IssueSeverity.ERROR,
                    messageIdFor(exception).getCode(),
                    describeError(exception)))));
  }

  private @NonNull List<ValidationInputCollector.ValidationInput> getFilesForValidation(
      @NonNull List<String> sources, ValidationInputCollector.Limits limits) throws IOException {
    return ValidationInputCollector.collect(sources, limits);
  }

  /** Merges the validation settings of the loaded module into the given context configuration. */
  private @NonNull ContextConfiguration withModuleValidation(
      @NonNull ContextConfiguration base, @NonNull ValidationModuleIndex moduleIndex) {
    final var moduleManifest = moduleIndex.getValidationModuleConfiguration();
    final var moduleProfilePolicy = ModuleProfilePolicy.fromManifest(moduleManifest);

    ValidationPolicyConfiguration validationPolicyConfiguration =
        new ValidationPolicyConfiguration(
            base.validationPolicy().validationLevelPolicy(),
            base.validationPolicy().unknownCodeSystemsPolicy(),
            base.validationPolicy().exampleCodeSystemsUsagePolicy(),
            base.validationPolicy().exampleUrlsUsagePolicy(),
            base.validationPolicy().exampleRestReferencesPolicy(),
            base.validationPolicy().recursiveModePolicy(),
            moduleManifest.anyExtensionsAllowed()
                ? ValidationPolicyConfiguration.AnyExtensionPolicy.ALLOWED
                : ValidationPolicyConfiguration.AnyExtensionPolicy.DISALLOWED,
            moduleProfilePolicy);

    return new ContextConfiguration(
        base.fhirRelease(),
        base.locale(),
        base.displayBehavior(),
        base.packageLoading(),
        base.terminology(),
        validationPolicyConfiguration);
  }

  static @NonNull ValidationOptions withValidationModuleOptions(
      @NonNull ValidationOptions base, @NonNull ValidationModuleManifest moduleManifest) {

    List<SuppressionRule> suppressionRules = getSuppressionRules(base, moduleManifest);

    return new ValidationOptions(
        base.profileToValidate(),
        base.profileFilterRegex(),
        base.validationMessagesFilterStrategy(),
        base.profileValidityPeriodCheckStrategy(),
        base.messageTransformations(),
        suppressionRules,
        moduleManifest.ignoredCodeSystems(),
        moduleManifest.ignoredValueSets());
  }

  static ValidationOptions withPackageGroupTransformations(
      @NonNull ValidationOptions base,
      @NonNull Collection<MessageTransformation> selectedGroupTransformations) {
    if (selectedGroupTransformations.isEmpty()) {
      return base;
    }
    final var transformations = new ArrayList<>(base.messageTransformations());
    transformations.addAll(selectedGroupTransformations);
    return new ValidationOptions(
        base.profileToValidate(),
        base.profileFilterRegex(),
        base.validationMessagesFilterStrategy(),
        base.profileValidityPeriodCheckStrategy(),
        transformations,
        base.suppressionRules(),
        base.ignoredCodeSystems(),
        base.ignoredValueSets(),
        base.selectedPackageGroup());
  }

  private @NonNull ValidationRequest createRequest(@NonNull FhirResource fhirResource) {
    return new ValidationRequest(fhirResource);
  }

  private @NonNull FhirResource createResource(
      ValidationInputCollector.ValidationInput validationInput) throws IOException {
    Path filePath = validationInput.path();

    final var contentType = Files.probeContentType(filePath);
    if (Objects.isNull(contentType)) {
      throw new ParsingException("Failed to detect the type of file for " + filePath);
    }

    final var content =
        ValidationInputCollector.readResourceBytes(validationInput, maximumFileBytes);
    if (contentType.toLowerCase(Locale.ROOT).contains("json")) {
      return new JsonFhirResource(content);
    } else if (contentType.toLowerCase(Locale.ROOT).contains("xml")) {
      return new XmlFhirResource(content);
    }

    throw new UnsupportedFileTypeException(
        filePath + " has an unsupported file type: " + contentType);
  }

  private void preloadCache(
      @NonNull ContextConfiguration contextConfiguration,
      @Nullable ValidationModule validationModule) {
    final var packageResolver =
        PackageResolverFactory.withConfiguration(contextConfiguration.packageLoading());
    final var fhriReleaseString = contextConfiguration.fhirRelease().alias();
    log.info("Loading core definitions for FHIR {}", fhriReleaseString);
    packageResolver.loadCore(contextConfiguration.fhirRelease());
    if (validationModule != null) {
      log.info(
          "Loading definitions from Validation Module '{}'",
          validationModule.configuration().name());
      packageResolver.loadModulePackages(validationModule.modulePath());
    }
  }

  private @NonNull ResourcePackageSelection detectPackagesToLoad(
      @NonNull ValidationCliConfig cliConfig,
      @NonNull ValidationPackageSelector validationPackageSelector,
      @NonNull FhirResource resource) {
    // Core packages must always be loaded
    final List<String> packagesToLoad =
        new ArrayList<>(cliConfig.context().fhirRelease().packages());

    // do not parse the resource profile, attempt to test directly against a package
    if (Objects.nonNull(implementationGuideToUse)) {
      packagesToLoad.add(implementationGuideToUse);
      return new ResourcePackageSelection(packagesToLoad, Optional.empty(), List.of(), List.of());
    }

    Optional<String> selectedPackageGroup = Optional.empty();
    List<String> selectedTransformationIds = List.of();
    List<MessageTransformation> selectedGroupTransformations = List.of();
    if (Objects.nonNull(cliConfig.module())) {
      final var selection =
          validationPackageSelector.selectForResource(
              resource, cliConfig.context().fhirRelease(), cliConfig.validationOptions());
      packagesToLoad.addAll(selection.packages());
      selectedPackageGroup = selection.packageGroup();
      selectedTransformationIds = selection.messageTransformationIds();
      selectedGroupTransformations = selection.messageTransformations();
    }
    // Translate all the tgz coordinate packages into remote ones (they are already in cache)
    return new ResourcePackageSelection(
        packagesToLoad.stream()
            .map(s ->
                s.contains(LocalArchive.PACKAGE_SEPARATOR)
                        && s.endsWith(LocalArchive.ARCHIVE_PACKAGE_EXTENSION)
                    ? LocalArchive.parse(s).coordinates()
                    : s)
            .toList(),
        selectedPackageGroup,
        selectedTransformationIds,
        selectedGroupTransformations);
  }

  private void logSelectedTransformations(
      Path resourcePath, ResourcePackageSelection packageSelection) {
    if (log.isInfoEnabled()) {
      final var transformationIds = packageSelection.messageTransformationIds();
      if (!transformationIds.isEmpty()) {
        log.info(
            "Selected message transformation IDs {} from package group '{}' for {}",
            transformationIds,
            packageSelection.packageGroup().orElse("unspecified"),
            resourcePath);
      }
    }
  }

  private void logSelectedPackages(Path resourcePath, ResourcePackageSelection packageSelection) {
    log.info(
        "Using FHIR package versions {} to validate resource '{}'",
        packageSelection.packages(),
        resourcePath);
  }

  private static @NonNull List<SuppressionRule> getSuppressionRules(
      @NonNull ValidationOptions base, @NonNull ValidationModuleManifest moduleManifest) {
    final var suppressionRules = new ArrayList<SuppressionRule>();
    final var baseRules = base.suppressionRules();
    if (baseRules != null) {
      suppressionRules.addAll(baseRules);
    }
    final var moduleRules = moduleManifest.globalSuppressionRules();
    if (moduleRules != null) {
      suppressionRules.addAll(moduleRules);
    }
    if (log.isDebugEnabled()) {
      log.debug("Total Suppression Rules loaded: {}", suppressionRules.size());
    }
    return suppressionRules;
  }

  private record ResourcePackageSelection(
      List<String> packages,
      Optional<String> packageGroup,
      List<String> messageTransformationIds,
      List<MessageTransformation> messageTransformations) {
    private ResourcePackageSelection {
      Objects.requireNonNull(packageGroup, "packageGroup");
      packages = List.copyOf(packages);
      messageTransformationIds = List.copyOf(messageTransformationIds);
      messageTransformations = List.copyOf(messageTransformations);
    }
  }

  private record ValidationSetup(
      ContextConfiguration contextConfiguration,
      ValidationPackageSelector packageSelector,
      Optional<ValidationModule> validationModule,
      ValidationCliConfig cliConfig) {}
}

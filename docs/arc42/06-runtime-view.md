# 6. Runtime View

This section describes the runtime behavior of the two main operations: **Validation** and
**Snapshot Generation**.

## 6.1 Validation — single resource

```mermaid
sequenceDiagram
    actor User
    participant CLI as FhirValidatorCommand
    participant Loader as ConfigLoader
    participant Module as ModuleLoader
    participant Inputs as ValidationInputCollector
    participant Selector as ValidationPackageSelector
    participant ContextProvider
    participant Batch as BatchValidationContextProvider
    participant Template as Template lease
    participant Factory as ValidatorFactory
    participant Validator as DefaultValidator
    participant Context as DefaultValidationContext
    participant Engine as HL7 ValidationEngine
    participant Reporter as ResultReporter
    User ->> CLI: validate resource(s)
    CLI ->> Loader: load config or build from options
    Loader -->> CLI: CLI configuration
    opt validation module selected
        CLI ->> Module: load JAR and META-INF/config.yaml
        Module -->> CLI: ValidationModule
        CLI ->> CLI: Build package index and project ModuleProfilePolicy
    end
    CLI ->> Inputs: collect bounded input list
    Inputs -->> CLI: validated paths and recorded sizes
    CLI ->> CLI: preload package cache
    CLI ->> ContextProvider: batchValidationContextProvider(config, parallelThreads)
    ContextProvider -->> CLI: batch-scoped provider
    loop each resource
        CLI ->> Inputs: bounded read and resource construction
        Inputs -->> CLI: FHIR resource
        opt module selected
            CLI ->> Selector: select packages for resource/profile/date
            Selector -->> CLI: package coordinates
        end
        CLI ->> Batch: acquire(package set)
        Batch -->> CLI: lease on initialized template
        CLI ->> Template: create isolated context clone
        Template -->> CLI: resource-owned ValidationContext
        CLI ->> Factory: withValidationContext(context)
        Factory -->> CLI: Validator
        CLI ->> Validator: validate request and options
        Validator ->> Context: validate resource
        Context ->> Engine: validate JSON or XML against profiles
        Engine -->> Context: OperationOutcome
        Context -->> Validator: engine-independent ValidationResult
        Validator -->> CLI: transformed and filtered result
        CLI ->> Context: close resource context
        CLI ->> Template: release lease
    end
    CLI ->> Batch: close after all resources finish
    CLI ->> Reporter: render and write report
    Reporter -->> User: HTML or JSON report and exit status
```

**Notes**

* The CLI retains `ValidationModuleIndex` for package and profile/version/date selection. It projects
  supported profile-family data and `errorOnUnknownProfile` into `ModuleProfilePolicy`, merged into
  `ValidationPolicyConfiguration` before opening the batch context provider. `ContextConfiguration`
  carries generic context settings; `DefaultValidationContext` receives no module index or manifest.
* For numeric `X.Y` profile canonicals, exact versions take precedence; otherwise, the module policy
  selects the highest matching `X.Y.Z` version, filtered to definitions loaded for that resource.
  The isolated context registers a deep-copied alias under `X.Y` so the unchanged root or embedded
  `meta.profile` resolves. The loaded full-version definition and its constraints are not mutated.
* With `errorOnUnknownProfile` enabled, an unsupported canonical or version fails validation. When
  disabled, the context reports a warning and continues without module-specific profile validation;
  supported profiles whose definitions were not loaded still fail. The same policy is applied to
  root profiles and profiles on recursively validated embedded resources.
* One batch-scoped provider is shared by the single-input and multi-input paths. It owns a capped,
  access-ordered package-set template cache; active leases protect templates from eviction. A
  template is only a clone source and is never used to validate a resource.
* The CLI creates a distinct context clone and validator for each resource. After validation, it
  closes the context and releases the lease. The batch provider is closed after single-resource
  validation completes or after all concurrent tasks finish.
* `DefaultValidationContext` converts the HL7 `OperationOutcome` into `ValidationResult`.
* The validator applies suppression, severity transformations, ignored-terminology handling, and
  severity filtering before the CLI derives the verdict. An informational no-error message is
  returned when suppression or filtering removes all findings.
* For direct library use, `ValidatorFactory.withCoreDefinitions(...)` and
  `withCustomPackages(...)` create owned contexts. Closing the validator closes those contexts.
  `withValidationContext(...)` uses the caller's context without cloning or taking ownership.
  A library caller must explicitly compose module loading, archive import, package selection,
  and the applicable validation options. See the [library guide](../user-guide/library-user-guide.md).

## 6.2 Validation — concurrent batch (virtual threads)

```mermaid
flowchart TB
    subgraph CLI["FhirValidatorCommand"]
        A["Collect paths and enforce<br/>count/size/total/depth limits"]
        B["Prepare paths and preload packages<br/>(resource bytes are not read yet)"]
        C["Open one batch-scoped<br/>context-template provider"]
        D{"One input?"}
    end
    A --> B --> C --> D
    D -->|" yes "| S["Synchronous validation task<br/>same provider and lease flow"]
    D -->|" no "| P["Build one Callable per path"]

    subgraph VT["BoundedValidationExecutor<br/>(virtual threads, at most --parallel-threads in flight)"]
        direction TB
        T1["Task:<br/>bounded read → select packages → acquire lease → clone context → validate"]
        T2["Task:<br/>bounded read → select packages → acquire lease → clone context → validate"]
        Tn["Task:<br/>bounded read → select packages → acquire lease → clone context → validate"]
    end
    P --> VT
    T1 & T2 & Tn -->|" Map.Entry&lt;file, ValidationResult&gt; "| AGG["Aggregate into resultMap"]
    S --> AGG
    AGG --> CLOSE["Close batch provider/templates"]
    CLOSE --> REP["ResultReporter.generateReport"]
    REP --> OUT["overall valid/invalid + HTML or JSON report"]
```

**Thread safety and bounds:** The CLI retains one `Callable` per collected path, but submits only a
sliding window of at most `--parallel-threads` tasks (default 5, valid range 1–32) to a
virtual-thread executor. Each task uses its own context clone and
`ValidatorFactory.withValidationContext(...)`. Package-set template initialization is reused only
within that invocation and while the capped cache retains the template. Per-resource failures are
converted to that resource's validation result. The CLI generates the report after the batch
finishes.

Input collection defaults to 1,000 files, 50 MiB per file, 500 MiB combined, and directory depth 32.
Hard ceilings are 10,000 files, 100 MiB per file, 1 GiB combined, and depth 64. Resource contents are
read with the per-file bound inside each task rather than eagerly retained for the whole batch.

## 6.3 Snapshot Generation

```mermaid
sequenceDiagram
    actor User
    participant CLI as SnapshotGeneratorCommand
    participant Loader as ConfigLoader
    participant Factory as SnapshotGeneratorFactory
    participant Generator as DefaultSnapshotGenerator
    participant Processor as DefaultPackageProcessor
    participant Resolver as PackageResolver
    participant Context as DefaultSnapshotGenerationContext
    participant Archive as PackageArchiveUtils
    participant Reporter as ResultReporter
    User ->> CLI: generate-snapshot --source P --output-dir O
    CLI ->> Loader: load config or build from options
    Loader -->> CLI: snapshot configuration
    CLI ->> Factory: create generator from context configuration
    Factory -->> CLI: SnapshotGenerator
    CLI ->> Generator: generateSnapshots(request, options)
    Generator ->> Processor: process selected roots
    Processor ->> Resolver: resolve explicitly supplied roots (source-only)
    Resolver -->> Processor: root package sources
    loop each newly discovered package
      Processor ->> Processor: stage package and apply matching patches
      Processor ->> Processor: read dependencies from staged manifest
      Processor ->> Resolver: resolve direct dependencies
      Resolver -->> Processor: dependency package source
    end
    Processor ->> Processor: Kahn-sort complete graph; reject cycles
    loop dependency-first package
      Processor ->> Context: generate snapshots with completed dependency closure
      Context -->> Processor: SnapshotGenerationResult
      alt no ERROR or FATAL findings
        Processor ->> Archive: stream package to temporary .tgz
        Archive -->> Processor: publish completed archive
      else generation errors
        Processor -->> Processor: fail package and block dependents
      end
    end
    Processor -->> Generator: per-package results
    Generator -->> CLI: aggregate result
    CLI ->> Reporter: render and write report
    Reporter -->> User: HTML or JSON report and exit status
```

**Key runtime properties**

* **Dependency preflight:** resolve the full transitive graph for selected roots before generating
  any snapshots. Import only explicit roots initially, stage and patch each reachable package once,
  then read dependencies from the patched manifests. Kahn's algorithm rejects cycles, including
  self-dependencies, before generation starts; unresolved dependencies stop preflight. Source-content
  conflicts are rejected when the same coordinate is encountered at different paths with differing
  directory content. This is not a universal source-provenance or cache-substitution guarantee. The
  processor generates dependencies before dependents and provides their transitive archived snapshots
  to downstream packages. Each concrete coordinate is generated and archived at most once per request.
  Cache hits reuse a materialized archive, but do not preserve the original generation diagnostics.
* **Package-group isolation:** in module mode, package groups remain distinct: the CLI creates one
  `SnapshotGenerator` for the invocation and executes one isolated multi-root request per selected
  manifest package group, allowing groups to reuse the initialized context template and archive
  caches without leaking dependencies across groups.
* **Generated-package precedence & lightweight cloning:** `DefaultSnapshotGenerationContext` runs
  directly on HL7's `SimpleWorkerContext` (via `SnapshotWorkerContextFactory`) rather than a full
  `ValidationEngine`, and receives completed transitive dependencies directly as `.tgz` archives
  streamed into memory (`NpmPackage.fromPackage(...)`) instead of re-extracting them to disk. When
  a generated `.tgz` archive replaces the configured FHIR core package, `DefaultSnapshotGenerationContext`
  bootstraps a core `SimpleWorkerContext` directly from that archive once per archive fingerprint
  and clones it in memory (`new SimpleWorkerContext(base)`) for subsequent packages in the graph,
  loading only each package's non-core transitive dependencies. Non-core package replacements
  rebuild the execution context without retaining the original package's resources; unavoidable
  built-ins are verified for deep equality and fail initialization on conflict. Package resources
  are read directly from `package/`, only newly generated StructureDefinitions are serialized back
  to their declared release, and `.index.json` is rebuilt once before archiving.
* **Streaming and archive safety:** `PackageArchiveUtils` sorts entry paths, normalizes TAR metadata,
  rejects unsafe archive entries, and enforces extraction limits when its `decompress` path is used
  (100,000 entries, 512 MiB per entry, 2 GiB total). Its compression path writes to a temporary file
  and publishes only after compression succeeds. These bounds do not cover original archives ingested
  through HL7's package manager or embedded module archives copied by `JarPackageLoader`.
* **Generated-archive reuse:** `SnapshotArchiveCache` can reuse a previously generated archive based
  on package content, dependency archives, and cache namespace. This is a file-backed cache, not a
  Caffeine cache.
* **Failure handling:** failed extraction removes partial output. Failed compression does not
  publish a partial final archive. A generation result containing ERROR or FATAL findings prevents
  that package from being archived; warnings alone do not. A generation failure blocks dependent
  packages while unrelated packages continue. The aggregate verdict reflects reported findings and
  processing failures, not complete FHIR conformance. Cache-hit diagnostics are replaced by a cache
  message, so a completed call or reused artifact is not a full semantic verification.
* **Context work:** the FHIR Context generates missing snapshots for StructureDefinitions with a
  base definition and writes them back into the working package directory. A package without
  StructureDefinitions produces a warning that generation was skipped. The Snapshot capability
  owns working-copy preparation and archiving, not the engine context.
* **Cleanup:** close the generator after processing. Closure releases its owned contexts and is
  idempotent. Persistent package and generated-archive caches are not removed by closing it.
  Prepared working copies and materialized dependency archives remain available until the request
  finishes, after execution contexts have closed, and are then removed on success or failure.

## 6.4 Configuration command

```mermaid
flowchart LR
    U["User"] -->|" configuration --config C --generate --fhir-version R4 "| G["ConfigGenerator"]
    U -->|" configuration --config C --validate "| L["ConfigLoader"]
    G --> W["write YAML to C"] --> R["ConfigurationReporter.printConfiguration"]
    L --> P["parse YAML → CliConfig"] --> R
    R --> OUT["console output"]
```

The `configuration` command generates a validation or snapshot configuration, or validates and
prints an existing one. Validation defaults to no remote package downloads (`--online-mode` opts in);
snapshot generation permits remote package downloads unless `--offline-mode` is set. Terminology
server use is configured separately.

The validation and snapshot CLI configurations have different top-level types. A module manifest
is a third, separate format. When `--config` is supplied, its configuration is used rather than
merged with corresponding context and module flags. Resource inputs and snapshot source/output
remain command arguments. Paths are relative to the process working directory, not the YAML file.
Unknown keys are rejected. Consumers must retain the parsing reason and available field or source
location when reporting failures. `--json`, not the YAML report format alone, selects JSON output.

## 6.5 Building a validation module

The template-derived module project executes the validator as a build tool. It is not rebuilding
or releasing the Reference Validator itself.

1. The publisher defines `META-INF/config.yaml`, package sources or coordinates, optional patches,
   and positive FHIR test instances. Snapshot and validation CLI settings reside in separate files.
2. During `generate-resources`, the parent's `build-snapshot` execution reads
   `snapshot.config.yaml`, resolves the declared groups, applies patches, and writes archives to
   `target/generated-resources/package/`. Registry and terminology access can be enabled here.
3. Maven packages the manifest, provider class and registration, and generated archives into the
   module JAR. Source archives under `src-package/` are not copied as separate source resources.
4. During `verify`, `validate-module` reads `validator.config.yaml`, loads the just-built JAR from
   `target/`, and validates `src/test/resources/fhir/` recursively. The recommended configuration
   disables both package downloads and remote terminology access to verify offline deployment.
5. The publisher reviews snapshot and validation reports. A non-zero CLI status fails the managed
   Maven execution through `blockSystemExit=true`. Expected-invalid examples require dedicated
   assertion tests rather than inclusion in this positive-test directory.

`mvn package` stops before verification. `mvn clean verify` runs both managed executions when the
child has activated the exec plugin. `mvn clean install` also verifies before local installation.
See the [module guide](../user-guide/module-user-guide.md) for project files and configuration.


# 4. Solution Strategy

## 4.1 Fundamental decisions

| Goal                            | Strategy                                                                                                                                                                              |
|---------------------------------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Authoritative conformance (Q1)  | **Wrap the HL7 Core Validator** (`FhirValidator`, snapshot utilities, `ValueSetExpander`) instead of re-implementing rules.                                                           |
| Separation of concerns (Q2)     | BCE-style packages and interfaces in `referencevalidator-lib`; the CLI and selected library boundaries avoid direct HL7 dependencies. There is no separate `core-lib` artifact.       |
| Thread safety (Q3)              | A batch-local, bounded template cache initializes each retained package set once; every resource gets a distinct context clone and validator. Templates are never validated directly. |
| Bounded archive processing (Q4) | Stream archive entry data, sort entries, normalize metadata, and publish output only after compression succeeds.                                                                      |
| Extensibility (Q5)              | External module JARs carry declarative manifests and generated packages. A separate template and managed parent support module authoring without changing the validator.              |
| Testability (Q6)                | **JUnit 5** unit tests (given-when-then, `@DisplayName`) + **ArchUnit** rules enforcing the layering and the "no HL7 in API" constraint.                                              |

## 4.2 How the pieces collaborate

* **CLI boundary (`referencevalidator-cli`)** parses arguments and YAML, loads modules, builds the
   `ValidationModuleIndex` used for package selection, and projects manifest profile settings into
   an immutable `ModuleProfilePolicy`. It merges that policy into `ValidationPolicyConfiguration`
   before creating validation contexts, collects inputs within configured bounds, schedules only the
   configured number of in-flight validations, and writes reports after results are collected.
* **Library (`referencevalidator-lib`)** contains the public interfaces and value types as well as
  the workflows and HL7-backed implementations. Packages such as `validation`, `snapshot`,
  `fhir_context`, `package_resolver`, and `valmodule` use `boundary`, `control`, and `entity`
  subpackages. The `ContextProvider` boundary opens a batch-scoped context provider; its control
  keeps a capped, access-ordered template cache and returns a separately owned context clone from
  each lease. `ValidatorFactory.withValidationContext(...)` supports caller-owned isolated contexts.
  `DefaultContextProvider`, `DefaultValidationContext`, `DefaultValidator`, `DefaultPackageResolver`,
  and `DefaultPackageProcessor` are current implementation names.
* **Module contract (`validation-module-api`)** defines `FhirValidationModule` and the
  `ValidationModuleManifest` model, including profile families, package groups, transformations,
  and suppression rules. The manifest spec in the code is 3.0. The current JAR loader uses the
  manifest, not SPI discovery or custom module validation code.
* **Module build support (`validation-module-parent`)** manages snapshot generation and validation
  of the built JAR. Module publishers activate the managed exec plugin in projects created from
  the external template. This build-time integration is separate from runtime module loading.

Library callers perform the same composition explicitly: load module metadata, import its archives
through Package Resolver, select the resource's packages, project the manifest to
`ModuleProfilePolicy`, and pass it through `ValidationPolicyConfiguration` when creating a context.
The context receives immutable policy data, not a `ValidationModuleIndex` or manifest. Loading
metadata alone does not configure a validator or apply module policies.

## 4.3 Package-selection algorithm (validity periods)

Package selection determines which FHIR definitions are available when validating a resource:

1. Parse the resource and read its single top-level profile. R4 profile and date extraction uses
   the R4 model directly, without converting embedded resources to another FHIR release.
   Multiple top-level `meta.profile`
   entries fail extraction. A Bundle or Parameters resource with no top-level profile does not
   borrow a profile from its entries or parameters. Without a root profile, package selection uses
   the module's sole package group if exactly one exists; otherwise extraction fails. An explicit
   profile override does not replace a missing root profile.
2. Apply any profile-filter regex to the extracted resource profile before applying an explicit
   override. Resolve the selected canonical and version against the module index. A versionless
   canonical uses the family's declared `defaultVersion`; absent that, use the sole declared
   version or highest numeric semantic version. Undeclared profile URLs may resolve through the
   family's canonical-base prefix. A requested `X.Y.Z` may use a declared `X.Y` for package
   routing, without rewriting the profile version checked in the context. A requested `X.Y`
   prefers an exact declared version, otherwise the highest matching `X.Y.Z` patch.
3. Evaluate `validityDateSource`, using a version-specific locator when defined. Timezone-bearing
   values are converted to a calendar date in Europe/Berlin. Values without a timezone retain their
   calendar date. A `dateTime` with day precision (`YYYY-MM-DD`) is usable; year- and month-only
   values are not. A usable date selects the first inclusive matching period in declaration order.
4. Without a date, use the single open-ended period. If all periods are closed, enabled validity
   checking fails package selection instead of silently proceeding without module packages.
5. A date outside all periods raises `ProfileOutsideValidityPeriodException` when period checking is
   enabled. If checking is disabled, no module package is selected for that date.

`ValidationModuleIndex` builds a lookup from loaded module metadata. `DefaultProfileValidityExtractor`
reads the profile and date, while `ValidationPackageSelector` applies the period-check policy.
For validation, the CLI separately projects the manifest's supported profile bases, names, versions,
defaults, and `errorOnUnknownProfile` setting into `ModuleProfilePolicy`. If the setting is enabled,
a requested definition or version that is missing from the loaded FHIR context causes validation to
fail. If it is disabled, the validator warns and continues with core FHIR validation; it does not
claim to have validated the requested profile. A profile loaded in the context can still be
validated even when its canonical base is not declared as a module family.

When module policy is active, embedded Bundle and Parameters resources are always recursively
validated in the parent's context and package set, including transitive dependencies. If an embedded
profile has a configured validity-date expression, the validator evaluates it against that child
using the same date-precision rules. The expression must select the parent's package group; a
mismatch fails validation without loading another group. These rules apply to module-backed
validation, not to every direct validator call.

When a resource declares `X.Y` and a matching full-version profile such as `X.Y.Z` is selected, the
context registers a deep-copied alias under the requested canonical version for that isolated
validation. An explicit `X.Y.Z` request is not silently aliased to another patch. The original
`StructureDefinition` and its fixed/profile constraints are unchanged.

Under validation contract R4.2, evaluation errors, multiple values, non-date values, and unusable
dates produce profile validity without a date. Year-only and year-month values are not precise
enough for period selection and follow this fallback too. Package selection then uses the
open-ended period, if available. A blank locator remains a profile-extraction failure under R4.5.

## 4.4 Fail-fast configuration

Module manifests are checked during construction: package-group and message-transformation
references must exist, validity dates cannot be reversed, and each version may have at most one
open-ended period. Profile-version defaults and map relationships are represented in the manifest
model. Keep behavioral edge cases, especially missing date-source results, covered by tests.

The Configuration Parser supplies shared JSON and YAML mappers, not a configuration-loading service.
Callers choose sources, define configuration types and precedence, and preserve field-level parsing
diagnostics when translating failures. Shared mappers must not be reconfigured by consumers.

## 4.5 Engine migration and behavioral compatibility

Version 3.0.0 replaces the HAPI-based validation engine with the HL7 Core Validation library.
HAPI-related model utilities may still occur in implementation dependencies. They do not constitute
a second validation engine. The [regression notes](../Regressions.md) identify changes in FHIRPath
syntax acceptance, unknown terminology severity, Bundle references, unversioned terminology
resolution, and validation of embedded resources.

Compatibility is established for a tested combination of validator, module, FHIR packages, and
policies. It cannot be inferred from successful module loading. Module publishers should correct
profile defects through upstream updates or documented build-time patches, pin terminology
versions where needed, and use narrowly scoped message policies only with an explicit rationale.
Recursive validation of embedded resources is configured in the FHIR Context, independently of
CLI directory traversal and module package selection. When enabled for Bundle or Parameters, the
HL7 validator's native `CHECK_VALID` traversal validates embedded resources in their owning
reference context, including their declared `meta.profile` values (or core profiles when absent).
When a child's declared profile matches a parent-allowed profile alternative, that choice is used
instead of evaluating unrelated alternatives. Parent structural and slicing constraints still
apply, and sibling-reference resolution remains in scope.


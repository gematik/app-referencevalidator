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
/// # FHIR Context
///
/// > Creates configured FHIR processing contexts for resource validation and snapshot generation.
///
/// `ContextConfiguration` selects the FHIR release, locale, message display behavior, package
/// loading policy, terminology settings, and validation policies. A context reports its configured
/// FHIR release and supports validation or snapshot generation according to its public interface.
/// The properties are used for configuring an internal FHIR Engine, currently based on the HL7 Core
/// validator.
///
/// ## Boundary
///
/// - `create-context-provider` — create a provider for configured FHIR contexts (R1).
/// - `create-validation-context` — create a validation context from configuration (R1).
/// - `create-validation-context-with-packages` — create a validation context with packages (R1).
/// - `clone-validation-context` — clone a validation context (R4).
/// - `clone-validation-context-with-packages` — clone a validation context with packages (R4).
/// - `create-snapshot-generation-context` — create a snapshot-generation context (R1).
/// - `create-snapshot-generation-context-with-packages` — create one with resolved packages (R1).
/// - `clone-snapshot-generation-context` — clone a snapshot-generation context (R4).
/// - `clone-snapshot-generation-context-with-packages` — clone one with resolved packages (R4).
/// - `report-fhir-release` — report the configured FHIR release (R1).
/// - `validate-resource` — validate a resource against supplied profiles (R2).
/// - `generate-snapshots` — generate snapshots for a package directory (R3).
/// - `report-package-cache-path` — return the configured package cache path (R5).
/// - `close-context` — release a context's ownership of temporary terminology-cache resources (R1).
/// - `open-batch-validation-context-provider` — open a batch-scoped provider for isolated contexts
///   backed by reusable package-set templates (R6).
/// - `acquire-package-set-lease` — retain a package-set template for a batch resource (R6).
/// - `create-isolated-validation-context` — obtain an isolated context from a package-set lease
///   (R6).
/// - `release-package-set-lease` — release a lease's ownership of its retained template (R6).
/// - `close-batch-validation-context-provider` — release templates after active leases end (R6).
///
/// Context operations use the library's resource, profile, package-resolution, and result types.
/// Resource parsing supports JSON and XML for both R4 and R5, and composition emits JSON using the
/// configured release. Concrete HL7 validation-engine types are not exposed in context operation
/// signatures.
///
/// ## Requirements
///
/// ### R1 — Context creation
///
/// - R1.1 When a context is created from a configuration, the FHIR Context shall report the FHIR
///   release selected by that configuration.
/// - R1.2 When a validation context is created without additional packages, the FHIR Context shall
///   make the base definitions (core packages) for its configured FHIR release available for
///   validation.
/// - R1.3 When a context is created with resolved packages, the FHIR Context shall make those
///   packages available to its validation or snapshot-generation operations.
/// - R1.4 When a context is closed, the FHIR Context shall release its ownership of temporary
///   terminology-cache resources and shall remove them only after all sharing contexts are closed.
///
/// ### R2 — Resource validation
///
/// - R2.1 When a resource is validated with one or more supplied profiles, the FHIR Context shall
///   validate the resource against those profiles and return the validation result.
/// - R2.2 When a resource is validated with no supplied profiles, the FHIR Context shall validate
///   the resource against the core FHIR structures for its configured release.
/// - R2.3 If a requested profile or version is unavailable in the validation context, then the FHIR
///   Context shall report a validation failure when `errorOnUnknownProfile` is enabled; otherwise
///   it shall report a warning and continue with core FHIR validation without claiming
///   profile-specific validation. A profile loaded in the context may be validated even if its
///   canonical base is not declared as a module profile family.
/// - R2.4 If a Bundle or Parameters resource includes embedded resources and a module profile
///   policy is configured, then the FHIR Context shall recursively validate each embedded resource
///   in the same context and package set as its parent, including resolved transitive dependencies.
///   The child shall be checked against its declared `meta.profile` values or core structures when
///   no profile is declared. An embedded profile need not be module-declared when its definition is
///   loaded in the context.
/// - R2.5 If an embedded profile has a manifest-configured validity-date expression, the FHIR
///   Context shall evaluate it against that embedded resource and require the selected package
///   group to match the parent resource's package group. If the groups differ or no group is valid,
///   the FHIR Context shall fail validation without loading another package group. This failure is
///   independent of `errorOnUnknownProfile`. A day-precision `dateTime` value (`YYYY-MM-DD`) shall
///   be treated as that calendar date during this check, just as it is for root package selection.
/// - R2.6 Profile versions shall be resolved according to the following rules:
///   - A versionless canonical uses the declared `defaultVersion`; if absent, it uses the sole
///     declared family version or the highest numeric semantic version. In a loaded context, if
///     that version is not available for the particular profile, it uses the highest loaded
///     semantic version for that canonical which is declared by the family.
///   - A requested `X.Y.Z` may use a declared `X.Y` version for package routing, but the requested
///     profile version shall remain unchanged and must be available in the context for profile
///     validation.
///   - For a requested `X.Y`, an exact loaded definition wins; otherwise the highest matching
///     loaded `X.Y.Z` patch is selected.
///   - Version routing shall not cause validation against a different explicitly requested patch.
///     Context-local aliases shall be deep copies and shall not alter the selected definition's
///     constraints.
///
/// ### R3 — Snapshot generation
///
/// - R3.1 When a package directory contains StructureDefinitions that have a base definition but no
///   snapshot, the FHIR Context shall generate their snapshots and write the generated definitions
///   back to the package directory.
/// - R3.2 If a package directory contains no StructureDefinitions, then the FHIR Context shall
///   return a warning result indicating that snapshot generation was skipped.
///
/// ### R4 — Context cloning
///
/// - R4.1 When a validation context is cloned with resolved packages, the FHIR Context shall retain
///   the source context's configuration and make the supplied packages available to validation.
/// - R4.2 When a snapshot-generation context is cloned with resolved packages, the FHIR Context
///   shall retain the source context's configuration and make the supplied packages available to
///   snapshot generation.
///
/// ### R5 — Package cache
///
/// - R5.1 The FHIR Context shall return the configured package cache path.
///
/// ### R6 — Batch validation contexts
///
/// - R6.1 When a batch requests a package set, the FHIR Context shall reuse its initialized
///   template while that package set remains retained by the batch provider.
/// - R6.2 When a resource requests a context from a package-set lease, the FHIR Context shall
///   return an isolated clone and shall not expose the reusable template for validation.
/// - R6.3 When a batch provider is closed, the FHIR Context shall release its retained templates
///   after active leases have been released.
///
/// ## Entities
///
/// - `ContextConfiguration` selects a FHIR release, locale, message display behavior, package
///   loading policy, terminology settings, and validation policies.
/// - `FhirRelease` identifies the supported FHIR release; R4 and R5 are the supported releases.
/// - `R4Version` identifies the supported FHIR R4 release and its core package set.
/// - `R5Version` identifies the supported FHIR R5 release and its core package set.
/// - `IssueSeverity` identifies the severity of a context result message.
/// - `DisplayBehaviorConfiguration` defines which validation messages and hints are displayed.
/// - `PackageDownloadConfiguration` defines whether remote package retrieval is allowed and where
///   package files are cached.
/// - `TerminologyConfiguration` defines terminology-server access and terminology cache settings.
/// - `ZtsTerminologyServerConfiguration` identifies the endpoints of a ZTS terminology server.
/// - `ValidationPolicyConfiguration` defines policy choices used when validating resources.
/// - `ModuleProfilePolicy` contains immutable profile bases, supported versions, defaults, and
///   unknown-profile behavior copied from the selected module manifest.
/// - `ValidationModuleIndex` resolves module profile versions, validity periods, package groups,
///   and message transformations for validation.
/// - `ProfileValidity` pairs a profile canonical with an optional resource validity date.
/// - `ContextResult` represents operation messages; `ResultMessage` carries message content, an
///   identifier, and its `IssueSeverity`.
/// - `MessageId` identifies a recognized validator message category.
///
/// ## Out of scope
///
/// - Resolve or Download the FHIR Packages from a remote server or a local cache.
/// - Define the Validation workflow
/// - Define the Snapshot Generation workflow
package de.gematik.refv.lib.fhir_context;

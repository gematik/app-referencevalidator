# Regressions from the Version 2.16.x to 3.0.0

With version 3.0.0, the Reference Validator replaces the HAPI FHIR Framework as its core validation engine with the
HL7 Core Validation library.

This upgrade introduces breaking changes and regressions in existing tests. This document records them as a reference
for future work and to support migration to the new validator version.

## R1 - Double quotes are not allowed in FHIRPath expressions

The newer validator does not accept FHIRPath expressions that use double quotes (`""`), because they do not conform to
the standard. Older FHIR profiles that use such expressions cannot be validated.

## R2 - Unknown Code Systems are not marked as Error

If a CodeSystem cannot be resolved during validation (for example, in offline mode without an available terminology
server), the validator returns a `WARNING` instead of an `ERROR`.

## R3 - References in Bundle are marked as Error when not found

If a Bundle contains external URLs or references to other resources that are unavailable or do not resolve within the
Bundle, the validator reports them as `ERROR`.

## R4 - CodeSystems and ValueSets resolution

If CodeSystems and ValueSets in a FHIR profile do not declare a version, they are automatically matched against
the latest FHIR release version (currently R5).
If you want to suppress the validation error that might come from this, you need to add a Message Transformation entry
in your configuration file, like:

```yaml
...
validationOptions:
  validationMessagesFilterStrategy: "KEEP_ALL"
  profileValidityPeriodCheckStrategy: "VALIDATE"
  messageTransformations:
    - severityLevelFrom: "error"
      severityLevelTo: "information"
      locatorString: "http://hl7.org/fhir/encounter-status#finished"
      messageId: "Unknown_Code_in_Version"
...
```

## R5 - Validation of children

By default, the HL7 Validator does not check the validity of the elements in a `Bundle` or `Parameters` resource.
The Reference Validator through the Configuration Option `recursiveModePolicy` can enable recursive validation of these
elements.

## R6 - Validation of mixed profiles

The Validator supports the validation of custom Implementation Guides through Modules that register a Canonical Base
URL. Attempting to validate FHIR Resources against Profile Canonicals that aren't registered in the Validation Module
configuration will result in an error ("Unknown Profile").

## R7 - Package Selection Strategy

The older validator could appear to choose the right package because it tried the configured package lists until one
validated. The current validator selects a single package group before validation. If no date is available, that group
must be explicitly configured as the version's open-ended fallback.

### What the older validator did

The old `GenericValidator` branches on whether a date locator is configured. With no locator, it validates against all the mapped lists. The function `validateUsingMultipleDependencyLists` stops at the first one that passes (old GenericValidator, candidate loop). So for package lists with a single entry, it tried its one configured package list. For lists with many entries, it tried all of them.

That was validation-driven fallback, not selection by version alone. If multiple package lists passed, the first one in config order won. It could therefore pick an older package list, and it did not enforce that list’s date range for profiles without a locator. With a locator configured but no date found, the old code instead returned a missing-creation-date error (old GenericValidator).

### What the current validator does

The current implementation extracts the root profile and any date from the configured validityDateSource (see: `DefaultProfileValidityExtractor`). It then selects a single group: the period matching the date, or, if there is no date, the version’s open-ended group. If there is no fallback and validity checking is enabled, it reports “No package group is available…” (see: `ValidationPackageSelector`).

### Implication

For a profile version with one intended package group, an open-ended group can provide version-based selection when the date is absent. For a given version, you must choose which of its package groups is the fallback: typically the newer one, since the canonical version does not contain enough information to determine which group is historically correct.

To reproduce the older “try each list until one passes” behavior exactly, the current selector would need a code path to try multiple groups when no date is available. That behavior is not provided by the current config alone, and it can accept a resource using the wrong package set. The current design instead requires an explicit fallback or a usable date.
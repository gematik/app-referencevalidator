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

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.hl7.fhir.instance.model.api.IPrimitiveType;
import org.hl7.fhir.model.Base;
import org.hl7.fhir.model.ValidationInformation.ValidationMode;
import org.hl7.fhir.model.ValidationInformation.ValidationReason;
import org.hl7.fhir.model.core.ElementDefinition;
import org.hl7.fhir.model.core.StructureDefinition;
import org.hl7.fhir.model.core.VersionResolutionRules;
import org.hl7.fhir.services.elementmodel.Element;
import org.hl7.fhir.services.validation.ValidatorSession;
import org.hl7.fhir.utilities.validation.ValidationMessage;
import org.hl7.fhir.utilities.validation.ValidationMessage.IssueSeverity;
import org.hl7.fhir.utilities.validation.ValidationMessage.IssueType;
import org.hl7.fhir.utilities.validation.ValidationMessage.Source;
import org.hl7.fhir.validation.instance.InstanceValidator;
import org.hl7.fhir.validation.instance.ResourcePercentageLogger;
import org.hl7.fhir.validation.instance.utils.ElementInfo;
import org.hl7.fhir.validation.instance.utils.NodeStack;
import org.hl7.fhir.validation.instance.utils.ValidationContext;
import org.hl7.fhir.validation.service.model.InstanceValidatorParameters;

/** Configured HL7 validator that preserves embedded-resource paths in diagnostics. */
@SuppressWarnings("java:S2637") // hostServices can be null
final class RecursiveInstanceValidator extends InstanceValidator {
  private static final String PROFILE_SELECTION_REJECTION_MESSAGE_ID =
      "REFV_INTERNAL_PROFILE_SELECTION_REJECTED";

  @SuppressWarnings("ConstantConditions") // HL7's own engine supplies null host/xver services here.
  RecursiveInstanceValidator(InstanceValidator configured, InstanceValidatorParameters parameters) {
    super(configured.getContext(), null, null, new ValidatorSession(), configured.getSettings());
    initializeFromParameters(parameters);
    setValidationLanguage(configured.getValidationLanguage());
    setNoExtensibleWarnings(configured.isNoExtensibleWarnings());
    setFetcher(configured.getFetcher());
    getImplementationGuides().addAll(configured.getImplementationGuides());
    getValidationControl().putAll(configured.getValidationControl());
    setAIService(configured.getAIService());
    setCacheFolder(configured.getCacheFolder());
    setLogProgress(configured.isLogProgress());
    setPolicyAdvisor(configured.getPolicyAdvisor());
  }

  @Override
  public boolean startInner(
      ValidationContext valContext,
      List<ValidationMessage> errors,
      Element resource,
      Element element,
      StructureDefinition defn,
      NodeStack stack,
      boolean checkSpecials,
      ResourcePercentageLogger pct,
      ValidationMode mode,
      boolean fromContained) {
    if (mode.getReason() == ValidationReason.MatchingSlice) {
      var declaredProfiles = declaredProfiles(element);
      if (!declaredProfiles.isEmpty()
          && declaredProfiles.stream()
              .noneMatch(declaredProfile -> isDeclaredProfileCompatible(declaredProfile, defn))) {
        errors.add(
            new ValidationMessage(
                    Source.InstanceValidator,
                    IssueType.STRUCTURE,
                    element.line(),
                    element.col(),
                    stack.getLiteralPath(),
                    "Resolved reference target declares "
                        + declaredProfiles
                        + " but does not declare target profile "
                        + defn.getVersionedUrl(),
                    IssueSeverity.ERROR)
                .setMessageId(PROFILE_SELECTION_REJECTION_MESSAGE_ID));
        return false;
      }
    }
    return super.startInner(
        valContext,
        errors,
        resource,
        element,
        defn,
        stack,
        checkSpecials,
        pct,
        mode,
        fromContained);
  }

  static boolean isProfileSelectionRejection(ValidationMessage message) {
    return PROFILE_SELECTION_REJECTION_MESSAGE_ID.equals(message.getMessageId());
  }

  @Override
  public boolean checkChildByDefinition(
      ValidationContext valContext,
      List<ValidationMessage> errors,
      StructureDefinition profile,
      ElementDefinition definition,
      Element resource,
      Element element,
      String actualType,
      NodeStack stack,
      boolean inCodeableConcept,
      boolean checkDisplayInContext,
      ElementInfo ei,
      String extensionUrl,
      ElementDefinition checkDefn,
      boolean isSlice,
      ResourcePercentageLogger pct,
      ValidationMode mode) {
    int firstChildMessage = errors.size();
    boolean valid =
        super.checkChildByDefinition(
            valContext,
            errors,
            profile,
            definition,
            resource,
            element,
            actualType,
            stack,
            inCodeableConcept,
            checkDisplayInContext,
            ei,
            extensionUrl,
            checkDefinitionForChild(checkDefn, ei.getElement()),
            isSlice,
            pct,
            mode);
    if (isEmbeddedResource(ei.getElement().getSpecial()) && ei.getElement().isResource()) {
      prefixChildMessages(errors, firstChildMessage, ei.getPath());
    }
    return valid;
  }

  private static ElementDefinition checkDefinitionForChild(
      ElementDefinition definition, Element child) {
    return isEmbeddedResource(child.getSpecial()) && child.isResource()
        ? selectChildProfileAlternative(definition, child)
        : definition;
  }

  static ElementDefinition selectChildProfileAlternative(
      ElementDefinition definition, Element child) {
    if (definition.getTypeList().size() != 1) {
      return definition;
    }
    var type = definition.getTypeFirstRep();
    if (type.getProfileList().size() < 2) {
      return definition;
    }
    var declaredProfiles = declaredProfiles(child);
    if (declaredProfiles.isEmpty()) {
      return definition;
    }
    var allowedProfiles =
        type.getProfileList().stream().map(IPrimitiveType::getValue).distinct().toList();
    var selectedProfiles =
        allowedProfiles.stream()
            .filter(allowed ->
                declaredProfiles.stream().anyMatch(declared -> profilesMatch(declared, allowed)))
            .toList();
    if (selectedProfiles.isEmpty() || selectedProfiles.size() == allowedProfiles.size()) {
      return definition;
    }

    var narrowedDefinition = definition.copy(Base.COPY_ALL);
    narrowedDefinition
        .getTypeFirstRep()
        .getProfileList()
        .removeIf(profile -> !selectedProfiles.contains(profile.getValue()));
    return narrowedDefinition;
  }

  static boolean profilesMatch(String declaredProfile, String allowedProfile) {
    if (!canonicalUrl(declaredProfile).equals(canonicalUrl(allowedProfile))) {
      return false;
    }
    var declaredVersion = canonicalVersion(declaredProfile);
    var allowedVersion = canonicalVersion(allowedProfile);
    if (declaredVersion.isEmpty() || allowedVersion.isEmpty()) {
      return true;
    }
    if (declaredVersion.equals(allowedVersion)) {
      return true;
    }
    return isMinorPatchPair(declaredVersion, allowedVersion)
        && minorVersion(declaredVersion).equals(minorVersion(allowedVersion));
  }

  private static List<String> declaredProfiles(Element resource) {
    var meta = resource.getNamedChild("meta", false);
    if (meta == null) {
      return List.of();
    }
    return meta.getChildrenByName("profile").stream()
        .map(Element::getValue)
        .filter(Objects::nonNull)
        .distinct()
        .toList();
  }

  private boolean isDeclaredProfileCompatible(
      String declaredProfile, StructureDefinition targetProfile) {
    if (profilesMatch(declaredProfile, targetProfile.getVersionedUrl())) {
      return true;
    }
    if (targetProfile
        .getUrl()
        .equals("http://hl7.org/fhir/StructureDefinition/" + targetProfile.getType())) {
      return true;
    }

    var currentProfile =
        getContext()
            .fetchResource(
                StructureDefinition.class, declaredProfile, VersionResolutionRules.defaultRule());
    Set<String> visitedBaseDefinitions = new HashSet<>();
    while (currentProfile != null && currentProfile.hasBaseDefinition()) {
      var baseDefinition = currentProfile.getBaseDefinition();
      if (profilesMatch(baseDefinition, targetProfile.getVersionedUrl())) {
        return true;
      }
      if (!visitedBaseDefinitions.add(baseDefinition)) {
        return false;
      }
      currentProfile =
          getContext()
              .fetchResource(
                  StructureDefinition.class, baseDefinition, VersionResolutionRules.defaultRule());
    }
    return false;
  }

  private static boolean isMinorPatchPair(String left, String right) {
    return left.matches("\\d+\\.\\d+") && right.matches("\\d+\\.\\d+\\.\\d+")
        || right.matches("\\d+\\.\\d+") && left.matches("\\d+\\.\\d+\\.\\d+");
  }

  private static String canonicalVersion(String canonical) {
    if (canonical == null) {
      return "";
    }
    int versionSeparator = canonical.indexOf('|');
    return versionSeparator < 0 ? "" : canonical.substring(versionSeparator + 1);
  }

  private static String minorVersion(String version) {
    var parts = version.split("\\.");
    return parts[0] + "." + parts[1];
  }

  private static String canonicalUrl(String canonical) {
    if (canonical == null) {
      return "";
    }
    int versionSeparator = canonical.indexOf('|');
    return versionSeparator < 0 ? canonical : canonical.substring(0, versionSeparator);
  }

  private static void prefixChildMessages(
      List<ValidationMessage> messages, int firstChildMessage, String childPath) {
    for (int messageIndex = firstChildMessage; messageIndex < messages.size(); messageIndex++) {
      var message = messages.get(messageIndex);
      var content = message.getMessage();
      if (content != null && !hasEmbeddedResourcePath(content)) {
        message.setMessage(stripPathComments(childPath) + ": " + content);
      }
    }
  }

  private static boolean hasEmbeddedResourcePath(String message) {
    return message.startsWith("Bundle.entry[") || message.startsWith("Parameters.parameter[");
  }

  private static String stripPathComments(String path) {
    return path.replaceAll("/\\*[^*]*\\*/", "");
  }

  private static boolean isEmbeddedResource(Element.SpecialElement special) {
    return special == Element.SpecialElement.BUNDLE_ENTRY
        || special == Element.SpecialElement.PARAMETER;
  }
}

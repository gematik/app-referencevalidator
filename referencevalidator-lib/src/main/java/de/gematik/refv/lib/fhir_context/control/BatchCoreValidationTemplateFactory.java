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

import de.gematik.refv.lib.exceptions.InitializationException;
import de.gematik.refv.lib.fhir_context.boundary.ContextProvider;
import de.gematik.refv.lib.fhir_context.boundary.ValidationContext;
import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.fhir_context.entity.PackageDownloadConfiguration;
import de.gematik.refv.lib.package_resolver.boundary.PackageResolver;
import de.gematik.refv.lib.package_resolver.control.DefaultPackageResolver;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Batch-scoped {@link ValidationContextTemplateFactory} that shares one core {@link
 * ValidationContext} template per {@link ContextConfiguration} across all package groups in a
 * batch, cloning it for each package-group template instead of rebuilding a core engine per group.
 */
final class BatchCoreValidationTemplateFactory
    implements ValidationContextTemplateFactory, AutoCloseable {

  private static final Logger log =
      LoggerFactory.getLogger(BatchCoreValidationTemplateFactory.class);

  private final ContextProvider contextProvider;
  private final Map<ContextConfiguration, ValidationContext> coreTemplates = new HashMap<>();
  private final Map<PackageDownloadConfiguration, PackageResolver> packageResolvers =
      new HashMap<>();

  BatchCoreValidationTemplateFactory(ContextProvider contextProvider) {
    this.contextProvider = Objects.requireNonNull(contextProvider, "contextProvider");
  }

  @Override
  public ValidationContext create(
      ContextConfiguration configuration, List<String> packageCoordinates)
      throws InitializationException {
    final var coreTemplate = getOrCreateCoreTemplate(configuration);
    final var resolvedPackages =
        packageCoordinates.isEmpty()
            ? List.<de.gematik.refv.lib.package_resolver.entity.ResolvedPackage>of()
            : getOrCreateResolver(configuration.packageLoading())
                .resolveList(packageCoordinates)
                .packages();
    synchronized (coreTemplate) {
      return coreTemplate.cloneContext(resolvedPackages);
    }
  }

  private synchronized ValidationContext getOrCreateCoreTemplate(
      ContextConfiguration configuration) {
    final var existing = coreTemplates.get(configuration);
    if (existing != null) {
      return existing;
    }
    final var created = contextProvider.validationContext(configuration);
    try {
      if (created instanceof DefaultValidationContext defaultContext) {
        defaultContext.prepareForConcurrentCloning();
      }
      coreTemplates.put(configuration, created);
      return created;
    } catch (Exception | Error failure) {
      try {
        created.close();
      } catch (Exception | Error closeFailure) {
        if (closeFailure != failure) {
          failure.addSuppressed(closeFailure);
        }
      }
      throw failure;
    }
  }

  private synchronized PackageResolver getOrCreateResolver(
      PackageDownloadConfiguration packageDownloadConfiguration) {
    return packageResolvers.computeIfAbsent(
        packageDownloadConfiguration, DefaultPackageResolver::new);
  }

  @Override
  public synchronized void close() {
    final var toClose = List.copyOf(coreTemplates.values());
    coreTemplates.clear();
    packageResolvers.clear();
    for (var template : toClose) {
      try {
        template.close();
      } catch (Exception e) {
        log.warn("Failed to close batch core validation template", e);
      }
    }
  }
}

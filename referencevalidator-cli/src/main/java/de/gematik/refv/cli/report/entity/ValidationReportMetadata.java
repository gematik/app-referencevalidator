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
package de.gematik.refv.cli.report.entity;

import de.gematik.refv.lib.fhir_context.entity.ContextConfiguration;
import de.gematik.refv.lib.validation.entity.ValidationOptions;
import java.util.Objects;
import org.jspecify.annotations.NonNull;
import org.jspecify.annotations.Nullable;

public record ValidationReportMetadata(
    @NonNull ContextConfiguration context,
    @NonNull ValidationOptions validationOptions,
    @NonNull String reportFormat,
    @Nullable ModuleInfo module) {

  public ValidationReportMetadata {
    Objects.requireNonNull(context, "The effective context configuration must be set");
    Objects.requireNonNull(validationOptions, "The effective validation options must be set");
    Objects.requireNonNull(reportFormat, "The report format must be set");
  }

  public record ModuleInfo(@NonNull String name, @NonNull String version) {
    public ModuleInfo {
      Objects.requireNonNull(name, "The validation module name must be set");
      Objects.requireNonNull(version, "The validation module version must be set");
    }
  }
}

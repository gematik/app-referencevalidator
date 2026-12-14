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
package de.gematik.refv.lib.fhir_context.entity;

import java.util.Collection;
import java.util.List;
import org.jspecify.annotations.NonNull;

/** Defines how the Results should be displayed. */
public interface ContextResult {
  @NonNull Collection<ResultMessage> messages();

  default @NonNull List<String> packagesUsed() {
    return List.of();
  }

  default @NonNull String asString() {
    final StringBuilder builder = new StringBuilder();
    builder.append("Result [\n");
    for (ResultMessage message : messages()) {
      builder
          .append(" Message: ")
          .append(message.severity())
          .append(" - ")
          .append(message.messageId())
          .append(": ")
          .append(message.messageContent())
          .append("\n");
    }
    builder.append("]\n");
    return builder.toString();
  }
}

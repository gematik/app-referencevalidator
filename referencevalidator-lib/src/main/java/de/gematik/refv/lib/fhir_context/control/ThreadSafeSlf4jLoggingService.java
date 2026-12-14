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

import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import org.hl7.fhir.utilities.logging.ILoggingService;
import org.slf4j.Logger;
import org.slf4j.Marker;
import org.slf4j.MarkerFactory;
import org.slf4j.event.Level;

/**
 * Thread-safe {@link ILoggingService} backed by SLF4J with pre-populated category markers, avoiding
 * concurrent modification of HL7's unsynchronized static marker map.
 */
final class ThreadSafeSlf4jLoggingService implements ILoggingService {

  private static final Map<LogCategory, Marker> MARKERS = createMarkers();
  private final Logger logger;

  ThreadSafeSlf4jLoggingService(Logger logger) {
    this.logger = Objects.requireNonNull(logger, "logger");
  }

  private static Map<LogCategory, Marker> createMarkers() {
    final var map = new EnumMap<LogCategory, Marker>(LogCategory.class);
    for (var category : LogCategory.values()) {
      map.put(category, MarkerFactory.getMarker(category.name().toLowerCase(Locale.ROOT)));
    }
    return Map.copyOf(map);
  }

  @Override
  public void logMessage(String message) {
    logger.info(message);
  }

  @Override
  public void logDebugMessage(LogCategory category, String message) {
    final var builder = logger.makeLoggingEventBuilder(Level.DEBUG);
    if (category != null) {
      builder.addMarker(MARKERS.get(category));
    }
    builder.setMessage(message).log();
  }
}

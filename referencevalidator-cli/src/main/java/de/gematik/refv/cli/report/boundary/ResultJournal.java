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
package de.gematik.refv.cli.report.boundary;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.gematik.refv.lib.fhir_context.entity.ContextResult;
import de.gematik.refv.lib.fhir_context.entity.ResultMessage;
import de.gematik.refv.lib.validation.entity.ValidationResult;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Append-only JSON Lines journal that persists every validation result as soon as it is available,
 * so that already validated files survive a crash of the process and can be resumed on the next
 * run.
 */
public final class ResultJournal implements AutoCloseable {
  static final String JOURNAL_SUFFIX = ".jsonl";
  private static final Logger log = LoggerFactory.getLogger(ResultJournal.class);
  private static final byte NEW_LINE = '\n';

  private final Path path;
  private final FileChannel channel;
  private final ObjectMapper objectMapper = new ObjectMapper();
  private final Map<String, ValidationResult> resumedResults;
  private final Set<String> recordedSources = new HashSet<>();
  private boolean writeFailureReported;

  private ResultJournal(Path path, FileChannel channel, Map<String, ValidationResult> resumed) {
    this.path = path;
    this.channel = channel;
    this.resumedResults = Collections.unmodifiableMap(resumed);
    this.recordedSources.addAll(resumed.keySet());
  }

  /** Returns the journal location belonging to the given report file. */
  public static @NonNull Path pathFor(@NonNull Path reportPath) {
    final var fileName = Objects.requireNonNull(reportPath.getFileName(), "reportPath").toString();
    return reportPath.resolveSibling(fileName + JOURNAL_SUFFIX);
  }

  /**
   * Opens the journal for appending, loading entries of a previous, interrupted run.
   *
   * @param path the journal file
   * @return the opened journal
   * @throws IOException if the journal cannot be read or opened
   */
  public static @NonNull ResultJournal open(@NonNull Path path) throws IOException {
    final var absolutePath = path.toAbsolutePath();
    if (absolutePath.getParent() != null) {
      Files.createDirectories(absolutePath.getParent());
    }
    final var channel =
        FileChannel.open(
            absolutePath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE);
    try {
      final var resumed = readCompleteEntries(channel, absolutePath);
      channel.position(channel.size());
      return new ResultJournal(absolutePath, channel, resumed);
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
  }

  /** Results persisted by a previous run, keyed by source path. */
  public @NonNull Map<String, ValidationResult> resumedResults() {
    return resumedResults;
  }

  public @NonNull Path path() {
    return path;
  }

  /** Whether every given source has a result persisted in this journal. */
  public synchronized boolean coversAll(@NonNull Collection<String> sources) {
    return recordedSources.containsAll(sources);
  }

  /**
   * Durably appends the result of a single source. Write failures are logged, not thrown, so that a
   * journal problem never aborts the validation itself.
   */
  public synchronized void append(@NonNull String source, @NonNull ContextResult result) {
    try {
      final var line =
          objectMapper.writeValueAsBytes(
              new Entry(source, List.copyOf(result.messages()), result.packagesUsed()));
      final var buffer = ByteBuffer.allocate(line.length + 1).put(line).put(NEW_LINE).flip();
      while (buffer.hasRemaining()) {
        channel.write(buffer);
      }
      channel.force(false);
      recordedSources.add(source);
    } catch (IOException e) {
      if (!writeFailureReported) {
        writeFailureReported = true;
        log.warn("Could not persist validation results to {}: {}", path, e.getMessage());
      }
    }
  }

  /** Closes and removes the journal, once its results are part of a written report. */
  public synchronized void delete() throws IOException {
    close();
    Files.deleteIfExists(path);
  }

  @Override
  public synchronized void close() throws IOException {
    if (channel.isOpen()) {
      channel.close();
    }
  }

  private static Map<String, ValidationResult> readCompleteEntries(FileChannel channel, Path path)
      throws IOException {
    final var size = channel.size();
    final var results = new LinkedHashMap<String, ValidationResult>();
    if (size == 0) {
      return results;
    }
    if (size > Integer.MAX_VALUE) {
      throw new IOException("Result journal " + path + " is too large to be resumed");
    }
    final var buffer = ByteBuffer.allocate((int) size);
    while (buffer.hasRemaining()) {
      if (channel.read(buffer, buffer.position()) < 0) {
        break;
      }
    }
    final var content = buffer.array();

    int lastNewLine = content.length - 1;
    while (lastNewLine >= 0 && content[lastNewLine] != NEW_LINE) {
      lastNewLine--;
    }
    if (lastNewLine < content.length - 1) {
      // A crash during a write can leave an incomplete trailing line behind
      log.warn("Discarding incomplete trailing entry of result journal {}", path);
      channel.truncate(lastNewLine + 1L);
    }

    final var objectMapper = new ObjectMapper();
    final var text = new String(content, 0, lastNewLine + 1, StandardCharsets.UTF_8);
    for (var line : text.split("\n")) {
      if (line.isBlank()) {
        continue;
      }
      try {
        final var entry = objectMapper.readValue(line, Entry.class);
        results.put(entry.source(), new ValidationResult(entry.messages(), entry.packagesUsed()));
      } catch (JsonProcessingException | RuntimeException e) {
        log.warn("Ignoring unreadable entry of result journal {}: {}", path, e.getMessage());
      }
    }
    return results;
  }

  record Entry(String source, List<ResultMessage> messages, List<String> packagesUsed) {
    Entry {
      packagesUsed = packagesUsed == null ? List.of() : List.copyOf(packagesUsed);
    }
  }
}

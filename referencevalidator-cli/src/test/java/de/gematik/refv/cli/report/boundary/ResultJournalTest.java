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

import static org.assertj.core.api.Assertions.assertThat;

import de.gematik.refv.lib.fhir_context.entity.IssueSeverity;
import de.gematik.refv.lib.validation.entity.ValidationResult;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ResultJournalTest {
  @TempDir Path tempDir;

  @Test
  void resumesPersistedResultsAfterReopening() throws IOException {
    var journalPath = ResultJournal.pathFor(tempDir.resolve("output.html"));
    var result = ValidationResult.forMessage(IssueSeverity.ERROR, "ID-1", "Broken");

    try (var journal = ResultJournal.open(journalPath)) {
      journal.append("a.xml", result);
    }
    try (var journal = ResultJournal.open(journalPath)) {
      journal.append("b.xml", ValidationResult.forMessage(IssueSeverity.INFORMATION, "OK", "Ok"));

      assertThat(journal.resumedResults()).containsOnlyKeys("a.xml");
      assertThat(journal.resumedResults().get("a.xml").messages())
          .containsExactlyElementsOf(result.messages());
      assertThat(journal.coversAll(List.of("a.xml", "b.xml"))).isTrue();
      assertThat(journal.coversAll(List.of("a.xml", "c.xml"))).isFalse();

      journal.delete();
    }
    assertThat(journalPath).doesNotExist();
  }

  @Test
  void discardsIncompleteTrailingEntryLeftByACrash() throws IOException {
    var journalPath = tempDir.resolve("output.json.jsonl");
    try (var journal = ResultJournal.open(journalPath)) {
      journal.append("a.xml", ValidationResult.forMessage(IssueSeverity.WARNING, "W", "Warn"));
    }
    Files.writeString(
        journalPath,
        "{\"source\":\"b.xml\",\"mess",
        StandardCharsets.UTF_8,
        StandardOpenOption.APPEND);

    try (var journal = ResultJournal.open(journalPath)) {
      journal.append("c.xml", ValidationResult.forMessage(IssueSeverity.WARNING, "W", "Warn"));
    }

    try (var journal = ResultJournal.open(journalPath)) {
      assertThat(journal.resumedResults()).containsOnlyKeys("a.xml", "c.xml");
    }
  }
}

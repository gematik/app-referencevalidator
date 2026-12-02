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
package de.gematik.refv.cli.commands.boundary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.Test;

class BoundedValidationExecutorTest {

  @Test
  void streamsCompletedResultsBeforeAFailingTask() {
    List<Callable<String>> tasks =
        List.of(
            () -> "first",
            () -> "second",
            () -> {
              throw new OutOfMemoryError("simulated crash");
            });
    var streamed = new ArrayList<String>();

    assertThatThrownBy(() -> BoundedValidationExecutor.runAll(tasks, 1, streamed::add))
        .isInstanceOf(ExecutionException.class);
    assertThat(streamed).containsExactly("first", "second");
  }
}

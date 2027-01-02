/*
 * Copyright 2026 alexisbinh
 *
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
 */

package dev.alexisbinh.openeco.service;

import java.sql.SQLException;
import java.util.function.LongSupplier;
import java.util.logging.Logger;

/** Tracks one polling stage. Access is serialized by the online account refresh guard. */
final class PollFailureTracker {
    private final String stage;
    private final LongSupplier clock;
    private long failures;
    private long lastWarning;

    PollFailureTracker(String stage, LongSupplier clock) {
        this.stage = stage;
        this.clock = clock;
    }

    void failed(Logger log, SQLException error) {
        long now = clock.getAsLong();
        if (++failures == 1 || now - lastWarning >= 60_000) {
            log.warning(stage + " failed (SQL state " + error.getSQLState() + ", attempts: " + failures + ")");
            lastWarning = now;
        }
    }

    void recovered(Logger log) {
        if (failures == 0) return;
        log.info(stage + " recovered after " + failures + " failed attempts.");
        failures = 0;
    }
}

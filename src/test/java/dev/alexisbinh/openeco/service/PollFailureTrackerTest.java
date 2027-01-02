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

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

import static org.mockito.Mockito.*;

class PollFailureTrackerTest {
    @Test void logsFirstFailureThenRateLimitsAndReportsRecovery() {
        var clock = new AtomicLong(0);
        var log = mock(Logger.class);
        var tracker = new PollFailureTracker("test poll", clock::get);
        var error = new SQLException("private database detail", "08000");
        tracker.failed(log, error);
        tracker.failed(log, error);
        verify(log).warning("test poll failed (SQL state 08000, attempts: 1)");
        verifyNoMoreInteractions(log);
        clock.set(60_000);
        tracker.failed(log, error);
        tracker.recovered(log);
        tracker.recovered(log);
        verify(log).warning("test poll failed (SQL state 08000, attempts: 3)");
        verify(log).info("test poll recovered after 3 failed attempts.");
        verifyNoMoreInteractions(log);
    }
}

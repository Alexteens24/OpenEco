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

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class LeaderboardExclusionsTest {

    @Test
    void emptyOrBlankEntriesExcludeNothing() {
        assertTrue(LeaderboardExclusions.of(null).isEmpty());
        assertTrue(LeaderboardExclusions.of(List.of()).isEmpty());
        assertTrue(LeaderboardExclusions.of(List.of("", "   ")).isEmpty());
        assertFalse(LeaderboardExclusions.of(List.of("Admin")).isEmpty());
    }

    @Test
    void matchesNamesCaseInsensitively() {
        LeaderboardExclusions exclusions = LeaderboardExclusions.of(List.of("  AdMiN "));

        assertTrue(exclusions.excludes(UUID.randomUUID(), "admin"));
        assertTrue(exclusions.excludes(UUID.randomUUID(), "ADMIN"));
        assertFalse(exclusions.excludes(UUID.randomUUID(), "Admins"));
    }

    @Test
    void matchesUuidEntries() {
        UUID accountId = UUID.randomUUID();
        LeaderboardExclusions exclusions = LeaderboardExclusions.of(List.of(accountId.toString()));

        assertTrue(exclusions.excludes(accountId, "RenamedAccount"));
        assertFalse(exclusions.excludes(UUID.randomUUID(), "RenamedAccount"));
    }

    @Test
    void combinesNameAndUuidEntries() {
        UUID accountId = UUID.randomUUID();
        LeaderboardExclusions exclusions = LeaderboardExclusions.of(List.of("Admin", accountId.toString()));

        assertEquals(1, exclusions.accountIds().size());
        assertEquals(1, exclusions.lowerCaseNames().size());
        assertTrue(exclusions.excludes(accountId, "SomeoneElse"));
        assertTrue(exclusions.excludes(UUID.randomUUID(), "admin"));
        assertFalse(exclusions.excludes(UUID.randomUUID(), "Player"));
    }
}

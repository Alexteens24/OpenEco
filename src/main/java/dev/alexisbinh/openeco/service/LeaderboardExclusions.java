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

import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

/**
 * Accounts hidden from balance leaderboards. Entries may be account names or UUIDs;
 * names match case-insensitively against the account's last-known name.
 */
public final class LeaderboardExclusions {

    public static final LeaderboardExclusions EMPTY = new LeaderboardExclusions(Set.of(), Set.of());

    private final Set<UUID> accountIds;
    private final Set<String> lowerCaseNames;

    private LeaderboardExclusions(Set<UUID> accountIds, Set<String> lowerCaseNames) {
        this.accountIds = accountIds;
        this.lowerCaseNames = lowerCaseNames;
    }

    public static LeaderboardExclusions of(Collection<String> entries) {
        if (entries == null || entries.isEmpty()) {
            return EMPTY;
        }
        Set<UUID> accountIds = new HashSet<>();
        Set<String> lowerCaseNames = new HashSet<>();
        for (String entry : entries) {
            if (entry == null) continue;
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) continue;
            try {
                accountIds.add(UUID.fromString(trimmed));
            } catch (IllegalArgumentException notUuid) {
                lowerCaseNames.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        if (accountIds.isEmpty() && lowerCaseNames.isEmpty()) {
            return EMPTY;
        }
        return new LeaderboardExclusions(Set.copyOf(accountIds), Set.copyOf(lowerCaseNames));
    }

    public boolean isEmpty() {
        return accountIds.isEmpty() && lowerCaseNames.isEmpty();
    }

    public boolean excludes(UUID accountId, String name) {
        if (isEmpty()) return false;
        if (accountId != null && accountIds.contains(accountId)) return true;
        return name != null && lowerCaseNames.contains(name.toLowerCase(Locale.ROOT));
    }

    public Set<UUID> accountIds() {
        return accountIds;
    }

    public Set<String> lowerCaseNames() {
        return lowerCaseNames;
    }
}

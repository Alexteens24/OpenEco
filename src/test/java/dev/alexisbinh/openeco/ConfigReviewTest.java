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

package dev.alexisbinh.openeco;

import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class ConfigReviewTest {
    @TempDir Path dir;

    @Test void safeCheck() throws Exception {
        Path file = dir.resolve("config.yml");
        String original = Files.readString(Path.of("src/main/resources/config.yml"));
        var defaults = new YamlConfiguration();
        defaults.loadFromString(original);
        Files.writeString(file, original);
        var first = ConfigReview.read(file.toFile(), defaults, null);
        assertTrue(first.errors.isEmpty(), first.errors.toString());
        String changed = original.replace("type: sqlite", "type: h2").replace("tax-percent: 0.0", "tax-percent: 5");
        Files.writeString(file, changed);
        var checked = ConfigReview.read(file.toFile(), defaults, first.candidate);
        assertTrue(checked.errors.isEmpty(), checked.errors.toString());
        assertTrue(checked.restart.contains("storage"));
        assertEquals("sqlite", checked.candidate.getString("storage.type"));
        assertEquals(5, checked.candidate.getInt("pay.tax-percent"));
        assertEquals(0, first.candidate.getInt("pay.tax-percent"));
        assertEquals(changed, Files.readString(file));
        Files.writeString(file, original.replace("tax-percent: 0.0", "tax-percent: 101")
                .replace("cooldown-seconds: 0", "cooldown-seconds: -1"));
        var errors = ConfigReview.read(file.toFile(), defaults, first.candidate).errors;
        assertTrue(errors.stream().anyMatch(e -> e.contains("tax-percent")));
        assertTrue(errors.stream().anyMatch(e -> e.contains("cooldown-seconds")));
        for (String bad : new String[]{"", "pay: [", changed.replace("tax-percent: 5", "tax-percent: abc")}) {
            Files.writeString(file, bad);
            assertFalse(ConfigReview.read(file.toFile(), defaults, first.candidate).errors.isEmpty());
            assertEquals(bad, Files.readString(file));
        }
    }
    @Test void diffShowsLiveAndRestartChangesWithoutSecrets() throws Exception {
        Path file = dir.resolve("config.yml");
        String original = Files.readString(Path.of("src/main/resources/config.yml"));
        var defaults = new YamlConfiguration();
        defaults.loadFromString(original);
        Files.writeString(file, original);
        var active = ConfigReview.read(file.toFile(), defaults, null).candidate;
        var next = new YamlConfiguration();
        next.loadFromString(original);
        next.set("storage.mysql.password", "never-show-this");
        next.set("pay.tax-percent", 5);
        next.set("history.retention-days", 7);
        next.set("commands.pay.name", "balance");
        next.save(file.toFile());
        var review = ConfigReview.read(file.toFile(), defaults, active);
        assertTrue(review.errors.isEmpty(), review.errors.toString());
        assertTrue(review.changes.contains("Live change · pay.tax-percent  0.0 → 5"));
        assertTrue(review.changes.contains("Restart required · storage.mysql.password"));
        assertFalse(review.changes.toString().contains("never-show-this"));
        assertTrue(review.warnings.stream().anyMatch(warning -> warning.contains("prune")));
        assertTrue(review.warnings.stream().anyMatch(warning -> warning.contains("shared")));
        assertEquals("never-show-this", YamlConfiguration.loadConfiguration(file.toFile()).getString("storage.mysql.password"));
    }
}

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

import net.kyori.adventure.text.Component;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MessagesTest {

    private static final Pattern LITERAL_MESSAGE_CALL = Pattern.compile(
            "messages\\.(?:send\\([^,]+,|get\\()\\s*\"([a-z0-9-]+)\"");

    @Test
    void getOrDefaultUsesProvidedFallbackWhenMessageKeyIsMissing() {
        Messages messages = new Messages(new YamlConfiguration());

        Component component = messages.getOrDefault("history-custom", "fallback text");

        assertEquals(Component.text("fallback text"), component);
    }

    @Test
    void everyConfiguredMessageKeyIsReferencedAndEveryRequiredKeyExistsInConfig() throws Exception {
        YamlConfiguration config = new YamlConfiguration();
        try (InputStream stream = getClass().getClassLoader().getResourceAsStream("config.yml")) {
            assertNotNull(stream, "config.yml must exist on the test classpath");
            config.loadFromString(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }

        ConfigurationSection section = config.getConfigurationSection("messages");
        assertNotNull(section, "config.yml must define messages section");
        Set<String> configuredKeys = section.getKeys(false);

        StringBuilder allSource = new StringBuilder();
        try (Stream<Path> files = Files.walk(Path.of("src/main/java"))) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                allSource.append(Files.readString(file)).append('\n');
            }
        }
        String joined = allSource.toString();

        List<String> unused = new ArrayList<>();
        for (String key : configuredKeys) {
            if (!joined.contains("\"" + key + "\"")) {
                unused.add(key);
            }
        }
        assertTrue(unused.isEmpty(), () -> "Unused messages.* keys in config.yml: " + unused);

        Set<String> requiredKeys = new HashSet<>();
        Matcher matcher = LITERAL_MESSAGE_CALL.matcher(joined);
        while (matcher.find()) {
            requiredKeys.add(matcher.group(1));
        }
        List<String> missing = requiredKeys.stream()
                .filter(key -> !configuredKeys.contains(key))
                .sorted()
                .toList();
        assertTrue(missing.isEmpty(), () -> "Missing messages.* keys in config.yml: " + missing);
    }
}
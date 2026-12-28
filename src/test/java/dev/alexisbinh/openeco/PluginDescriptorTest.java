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

import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginDescriptorTest {

    private static final Pattern COMPILE_ONLY_COORDINATE = Pattern.compile(
            "compileOnly\\(\"([^:\"]+):([^:\"]+):([^\"]+)\"");

    @Test
    void pluginDescriptorPointsAtRealEntrypointsAndProvidesCompatibilityAlias() throws Exception {
        YamlConfiguration descriptor = loadResource("paper-plugin.yml");

        assertEquals("dev.alexisbinh.openeco.OpenEcoPlugin", descriptor.getString("main"));
        assertEquals("dev.alexisbinh.openeco.OpenEcoLoader", descriptor.getString("loader"));
        assertEquals("openeco", descriptor.getString("name"));
        assertTrue(descriptor.getBoolean("has-open-classloader"));
        assertTrue(descriptor.getStringList("provides").contains("OpenEco"));
        assertEquals("op", descriptor.getString("permissions.openeco.migrator.admin.default"));
    }

    @Test
    void vaultLoadsAfterOpenEcoSoConsumersSeeTheEconomyService() throws Exception {
        YamlConfiguration descriptor = loadResource("paper-plugin.yml");

        ConfigurationSection server = descriptor.getConfigurationSection("dependencies.server");
        assertNotNull(server, "paper-plugin.yml must declare server dependencies");
        ConfigurationSection vault = server.getConfigurationSection("Vault");
        assertNotNull(vault, "Vault dependency missing");
        assertEquals("AFTER", vault.getString("load"));
        assertTrue(vault.getBoolean("required"));
        assertTrue(vault.getBoolean("join-classpath"));

        assertEquals("BEFORE", server.getConfigurationSection("PlaceholderAPI").getString("load"));
    }

    @Test
    void runtimeLibrariesMatchBuildGradleVersions() throws Exception {
        Map<String, String> buildVersions = extractCompileOnlyVersions(Path.of("build.gradle.kts"));

        int checked = 0;
        for (String coordinate : loadRuntimeLibraries()) {
            String[] parts = coordinate.split(":");
            assertEquals(3, parts.length, "library coordinate must be group:artifact:version: " + coordinate);
            String key = parts[0] + ":" + parts[1];
            assertTrue(buildVersions.containsKey(key),
                    () -> "openeco-libraries.txt declares " + key + " but build.gradle.kts has no compileOnly entry");
            assertEquals(buildVersions.get(key), parts[2],
                    () -> "openeco-libraries.txt version for " + key
                            + " must match build.gradle.kts (Dependabot does not update the descriptor)");
            checked++;
        }
        assertTrue(checked >= 6, "expected the six runtime libraries, found " + checked);
    }

    private static Map<String, String> extractCompileOnlyVersions(Path buildFile) throws Exception {
        Map<String, String> versions = new HashMap<>();
        String content = Files.readString(buildFile);
        Matcher matcher = COMPILE_ONLY_COORDINATE.matcher(content);
        while (matcher.find()) {
            versions.put(matcher.group(1) + ":" + matcher.group(2), matcher.group(3));
        }
        return versions;
    }

    private static java.util.List<String> loadRuntimeLibraries() throws Exception {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(
                openResource("openeco-libraries.txt"), StandardCharsets.UTF_8))) {
            return reader.lines().map(String::trim)
                    .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                    .toList();
        }
    }

    private static YamlConfiguration loadResource(String name) throws Exception {
        YamlConfiguration descriptor = new YamlConfiguration();
        try (InputStream stream = openResource(name)) {
            descriptor.loadFromString(new String(stream.readAllBytes(), StandardCharsets.UTF_8));
        }
        return descriptor;
    }

    private static InputStream openResource(String name) {
        InputStream stream = PluginDescriptorTest.class.getClassLoader().getResourceAsStream(name);
        assertNotNull(stream, name + " must be present on the test classpath");
        return stream;
    }
}

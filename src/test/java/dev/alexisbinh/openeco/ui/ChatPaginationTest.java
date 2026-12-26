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

package dev.alexisbinh.openeco.ui;

import dev.alexisbinh.openeco.Messages;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ChatPaginationTest {

    private static Messages messages() {
        YamlConfiguration config = new YamlConfiguration();
        config.set("messages.dialog-prev", "PREV");
        config.set("messages.dialog-next", "NEXT");
        return new Messages(config);
    }

    @Test
    void rendersClickCommandPerSide() {
        Component line = ChatPagination.line(messages(), "baltop-nav", "<prev> | <next>",
                "/openeco:baltop 1", "/openeco:baltop 3");

        assertEquals(List.of("/openeco:baltop 1", "/openeco:baltop 3"), clickCommands(line));
        assertEquals("PREV | NEXT", plain(line));
    }

    @Test
    void missingSideRendersEmptyAndUnclickable() {
        Component line = ChatPagination.line(messages(), "baltop-nav", "<prev> | <next>",
                null, "/openeco:baltop 2");

        assertEquals(List.of("/openeco:baltop 2"), clickCommands(line));
        assertEquals(" | NEXT", plain(line));
    }

    private static String plain(Component component) {
        return PlainTextComponentSerializer.plainText().serialize(component);
    }

    private static List<String> clickCommands(Component component) {
        List<String> commands = new ArrayList<>();
        collectCommands(component, commands);
        return commands;
    }

    private static void collectCommands(Component component, List<String> out) {
        ClickEvent<?> click = component.clickEvent();
        if (click != null && click.payload() instanceof ClickEvent.Payload.Text text) {
            out.add(text.value());
        }
        for (Component child : component.children()) {
            collectCommands(child, out);
        }
    }
}

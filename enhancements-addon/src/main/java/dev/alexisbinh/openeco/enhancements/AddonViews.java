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

package dev.alexisbinh.openeco.enhancements;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;

import java.util.List;

final class AddonViews {
    record Link(String label, String command) {}

    private final boolean dialogs;

    AddonViews(boolean dialogs) {
        this.dialogs = dialogs && hasDialogs();
    }

    private static boolean hasDialogs() {
        try {
            Class.forName("io.papermc.paper.dialog.Dialog", false, AddonViews.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError ignored) {
            return false;
        }
    }

    void show(CommandSender sender, String heading, List<String> lines, List<Link> links) {
        if (dialogs && sender instanceof Player player) {
            DialogViews.show(player, heading, lines, links);
            return;
        }
        sender.sendMessage(Component.text(heading));
        lines.forEach(line -> sender.sendMessage(Component.text(line)));
        for (Link link : links) {
            sender.sendMessage(Component.text("[" + link.label() + "]").clickEvent(ClickEvent.runCommand(link.command())));
        }
    }
}

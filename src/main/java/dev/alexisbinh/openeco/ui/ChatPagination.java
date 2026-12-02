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
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.jetbrains.annotations.Nullable;

/**
 * Clickable Prev/Next line for the chat fallback of paged commands. A missing
 * side renders as an empty component so the configured separator still parses.
 */
public final class ChatPagination {

    private ChatPagination() {
    }

    public static Component line(Messages messages, String navKey, String navDefault,
                                 @Nullable String prevCommand, @Nullable String nextCommand) {
        return messages.getOrDefault(navKey, navDefault,
                Placeholder.component("prev", link(messages, "dialog-prev", "<aqua>« Prev", prevCommand)),
                Placeholder.component("next", link(messages, "dialog-next", "<aqua>Next »", nextCommand)));
    }

    private static Component link(Messages messages, String labelKey, String labelDefault,
                                  @Nullable String command) {
        if (command == null) {
            return Component.empty();
        }
        return messages.getOrDefault(labelKey, labelDefault)
                .clickEvent(ClickEvent.runCommand(command))
                .hoverEvent(HoverEvent.showText(Component.text(command)));
    }
}

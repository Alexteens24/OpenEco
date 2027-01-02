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

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;

import java.util.List;

final class DialogViews {
    private DialogViews() {}

    static void show(Player player, String heading, List<String> lines, List<AddonViews.Link> links) {
        var base = DialogBase.builder(Component.text(heading))
                .body(lines.stream().<DialogBody>map(line -> DialogBody.plainMessage(Component.text(line))).toList())
                .build();
        var close = ActionButton.create(Component.text("Close"), null, 100, null);
        var actions = links.stream().map(link -> ActionButton.create(Component.text(link.label()), null, 100,
                DialogAction.staticAction(ClickEvent.runCommand(link.command())))).toList();
        var type = actions.isEmpty() ? DialogType.notice(close) : DialogType.multiAction(actions, close, 2);
        player.showDialog(Dialog.create(factory -> factory.empty().base(base).type(type)));
    }
}

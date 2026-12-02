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

import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.body.DialogBody;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The only class that touches the Paper Dialog API. It must never be referenced
 * from fields, casts, or catch clauses: {@link UiSupport} probes for the dialog
 * classes first and only then constructs this presenter through
 * {@link PaperDialogFactory}, so the plugin still loads on older servers.
 *
 * <p>Buttons re-run our own namespaced commands; null-command buttons close the
 * dialog (the API treats a null action as close). Button width, column count,
 * escape handling and close buttons all come from {@link UiSettings}.
 */
final class PaperDialogPresenter implements DialogPresenter {

    @Override
    public void showBalance(Player player, BalancePanel panel, UiSettings settings) {
        List<ActionButton> shortcuts = buttons(panel.shortcuts(), settings);
        DialogType type;
        if (!shortcuts.isEmpty()) {
            type = DialogType.multiAction(shortcuts, buttonOrNull(panel.close(), settings),
                    settings.buttonColumns());
        } else if (panel.close() != null) {
            type = DialogType.notice(button(panel.close(), settings));
        } else {
            type = DialogType.notice();
        }
        show(player, panel.title(), List.of(panel.body()), type, settings);
    }

    @Override
    public void showPaged(Player player, PagedPanel panel, UiSettings settings) {
        List<ActionButton> nav = new ArrayList<>(2);
        if (panel.prev() != null) {
            nav.add(button(panel.prev(), settings));
        }
        if (panel.next() != null) {
            nav.add(button(panel.next(), settings));
        }
        DialogType type;
        if (!nav.isEmpty()) {
            type = DialogType.multiAction(nav, buttonOrNull(panel.close(), settings),
                    settings.buttonColumns());
        } else if (panel.close() != null) {
            type = DialogType.notice(button(panel.close(), settings));
        } else {
            type = DialogType.notice();
        }
        show(player, panel.title(), panel.lines(), type, settings);
    }

    @Override
    public void showPayConfirmation(Player player, PayConfirmPanel panel, UiSettings settings) {
        show(player, panel.title(), List.of(panel.body()),
                DialogType.confirmation(button(panel.confirm(), settings),
                        button(panel.cancel(), settings)), settings);
    }

    private static void show(Player player, Component title, List<Component> lines,
                             DialogType type, UiSettings settings) {
        List<DialogBody> body = new ArrayList<>(lines.size());
        for (Component line : lines) {
            body.add(DialogBody.plainMessage(line));
        }
        DialogBase base = DialogBase.builder(title)
                .canCloseWithEscape(settings.canCloseWithEscape())
                .body(body)
                .build();
        player.showDialog(Dialog.create(factory -> factory.empty().base(base).type(type)));
    }

    private static List<ActionButton> buttons(List<NavButton> buttons, UiSettings settings) {
        List<ActionButton> result = new ArrayList<>(buttons.size());
        for (NavButton button : buttons) {
            result.add(button(button, settings));
        }
        return result;
    }

    private static @Nullable ActionButton buttonOrNull(@Nullable NavButton button, UiSettings settings) {
        return button == null ? null : button(button, settings);
    }

    private static ActionButton button(NavButton button, UiSettings settings) {
        DialogAction action = button.command() == null
                ? null
                : DialogAction.staticAction(ClickEvent.runCommand(button.command()));
        return ActionButton.create(button.label(), button.tooltip(), settings.buttonWidth(), action);
    }
}

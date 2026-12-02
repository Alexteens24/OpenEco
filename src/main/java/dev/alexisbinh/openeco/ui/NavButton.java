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

import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.Nullable;

/**
 * One dialog button. A {@code null} command makes the button close the dialog,
 * which is how close/cancel buttons are expressed; a {@code null} tooltip shows
 * no hover text.
 */
public record NavButton(Component label, @Nullable Component tooltip, @Nullable String command) {

    public NavButton(Component label, @Nullable String command) {
        this(label, null, command);
    }
}

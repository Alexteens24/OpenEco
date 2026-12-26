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

import org.jetbrains.annotations.Nullable;

/**
 * Detects whether the runtime ships the Paper Dialog API (Paper/Folia 1.21.7+).
 * The plugin compiles against the latest stable Paper API (26.x) but must still load on 1.21+.
 */
public final class UiSupport {

    private static final boolean DIALOG_API_AVAILABLE = probeDialogApi();

    private UiSupport() {
    }

    public static boolean dialogApiAvailable() {
        return DIALOG_API_AVAILABLE;
    }

    /** Returns {@code null} when the server has no Dialog API; never throws. */
    public static @Nullable DialogPresenter createPresenter() {
        if (!DIALOG_API_AVAILABLE) {
            return null;
        }
        try {
            return PaperDialogFactory.create();
        } catch (LinkageError e) {
            return null;
        }
    }

    private static boolean probeDialogApi() {
        try {
            Class.forName("io.papermc.paper.dialog.Dialog", false, UiSupport.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError e) {
            return false;
        }
    }
}

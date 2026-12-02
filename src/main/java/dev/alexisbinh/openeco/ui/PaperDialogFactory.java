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

/**
 * Indirection that keeps {@link PaperDialogPresenter} from being resolved when
 * {@link UiSupport} is verified: only invoking this factory loads the dialog
 * classes, and that only happens after the availability probe succeeded.
 */
final class PaperDialogFactory {

    private PaperDialogFactory() {
    }

    static DialogPresenter create() {
        return new PaperDialogPresenter();
    }
}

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

package dev.alexisbinh.openeco.service;

import net.kyori.adventure.key.InvalidKeyException;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.configuration.file.FileConfiguration;

import java.util.Locale;
import java.util.Objects;

/**
 * Optional sound played to a player as feedback for a payment, configured under a
 * {@code notifications.<event>.sound} section (for example {@code notifications.pay-received.sound}).
 *
 * @param enabled whether the sound is played at all
 * @param key     namespaced sound key, for example {@code entity.experience_orb.pickup}
 * @param volume  playback volume, zero or greater
 * @param pitch   playback pitch, between {@value #MIN_PITCH} and {@value #MAX_PITCH}
 */
public record NotificationSound(boolean enabled, Key key, float volume, float pitch) {

    public static final float MIN_PITCH = 0.5F;
    public static final float MAX_PITCH = 2.0F;

    /** Default for {@code notifications.pay-received.sound}: configured but switched off. */
    public static final NotificationSound PAY_RECEIVED_DEFAULT =
            new NotificationSound(false, Key.key("entity.experience_orb.pickup"), 1.0F, 1.2F);

    /** Default for {@code notifications.pay-sent.sound}: configured but switched off. */
    public static final NotificationSound PAY_SENT_DEFAULT =
            new NotificationSound(false, Key.key("block.note_block.chime"), 1.0F, 1.0F);

    public NotificationSound {
        Objects.requireNonNull(key, "key");
        if (!Float.isFinite(volume) || volume < 0.0F) {
            throw new IllegalArgumentException("volume must be 0 or greater");
        }
        if (!Float.isFinite(pitch) || pitch < MIN_PITCH || pitch > MAX_PITCH) {
            throw new IllegalArgumentException("pitch must be between " + MIN_PITCH + " and " + MAX_PITCH);
        }
    }

    /**
     * Reads the sound at {@code basePath} (a section such as {@code notifications.pay-sent.sound}),
     * falling back to {@code defaults} for missing values.
     *
     * @throws IllegalArgumentException if the key, volume or pitch is invalid
     */
    static NotificationSound from(FileConfiguration config, String basePath, NotificationSound defaults) {
        String rawKey = config.getString(basePath + ".key", defaults.key().asString());
        try {
            Key key = Key.key(rawKey == null ? defaults.key().asString() : rawKey.trim().toLowerCase(Locale.ROOT));
            return new NotificationSound(
                    config.getBoolean(basePath + ".enabled", defaults.enabled()),
                    key,
                    (float) config.getDouble(basePath + ".volume", defaults.volume()),
                    (float) config.getDouble(basePath + ".pitch", defaults.pitch()));
        } catch (InvalidKeyException e) {
            throw new IllegalArgumentException(basePath + ".key is not a valid sound key: " + rawKey, e);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(basePath + ": " + e.getMessage(), e);
        }
    }

    /** Builds the Adventure sound to play. */
    public Sound toSound() {
        return Sound.sound(key, Sound.Source.MASTER, volume, pitch);
    }
}

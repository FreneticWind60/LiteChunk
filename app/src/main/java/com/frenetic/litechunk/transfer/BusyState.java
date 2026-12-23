/*
 * Copyright 2026 FreneticWind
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

package com.frenetic.litechunk.transfer;

import com.frenetic.litechunk.io.ChineseImport;
import com.frenetic.litechunk.ui.ChineseActions;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The single source of the two "a Chinese background action is mid-flight" flags: the archive-level Chinese import
 * ({@link ChineseImport}) and the XOR encrypt/decrypt action ({@link ChineseActions}).
 *
 * <p>Both must not run concurrently, and every entry point (both actions themselves, starting a conversion, and the
 * guard dialogs) asks the same question through {@link #any()} instead of peeking at each other's internals.
 */
public final class BusyState {

    private static final AtomicBoolean IMPORT = new AtomicBoolean(false);
    private static final AtomicBoolean CRYPTO = new AtomicBoolean(false);

    private BusyState() {
    }

    /** True while either the Chinese import or the encrypt/decrypt action is running. */
    public static boolean any() {
        return IMPORT.get() || CRYPTO.get();
    }

    public static boolean importBusy() {
        return IMPORT.get();
    }

    public static boolean cryptoBusy() {
        return CRYPTO.get();
    }

    /** Claims the import slot; false when it is already claimed. */
    public static boolean importBegin() {
        return IMPORT.compareAndSet(false, true);
    }

    public static void importEnd() {
        IMPORT.set(false);
    }

    /** Claims the encrypt/decrypt slot; false when it is already claimed. */
    public static boolean cryptoBegin() {
        return CRYPTO.compareAndSet(false, true);
    }

    public static void cryptoEnd() {
        CRYPTO.set(false);
    }
}

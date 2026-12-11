package com.threerings.froth;

import co.frenchpress.SteamSession;
import java.util.logging.Logger;

/**
 * Shim for froth's SteamAPI: no libsteam_api.so; must precede projectx-pcode.jar on the classpath.
 */
public class SteamAPI {
    private static final Logger log = Logger.getLogger(SteamAPI.class.getName());

    public static boolean init() {
        if (_initialized) return true;
        log.info("[frenchpress] SteamAPI.init() entered");
        _initialized = SteamSession.get() != null;
        log.info("[frenchpress] SteamAPI.init() -> " + _initialized);
        if (_initialized) {
            // SK's boot waits on steamServersConnected() at its "connecting to Steam" gate.
            _fireConnectedOnNextTick = true;
        }
        return _initialized;
    }

    public static boolean hasLibrary() {
        return SteamSession.get() != null;
    }

    public static boolean isInitialized() {
        return _initialized;
    }

    public static boolean isSteamRunning() {
        return _initialized;
    }

    public static void shutdown() {
        if (!_initialized) return;
        SteamSession s = SteamSession.get();
        if (s != null) s.disconnect();
        _initialized = false;
    }

    public static void runCallbacks() {
        if (!_initialized) return;
        if (_fireConnectedOnNextTick) {
            _fireConnectedOnNextTick = false;
            SteamUser.fireServersConnected();
        }
    }

    private static volatile boolean _initialized;
    private static volatile boolean _fireConnectedOnNextTick;
}

package co.frenchpress;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.authentication.AuthPollResult;
import in.dragonbra.javasteam.steam.authentication.AuthSessionDetails;
import in.dragonbra.javasteam.steam.authentication.AuthenticationException;
import in.dragonbra.javasteam.steam.authentication.CredentialsAuthSession;
import in.dragonbra.javasteam.steam.authentication.IAuthenticator;
import in.dragonbra.javasteam.steam.authentication.QrAuthSession;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.FreeLicenseCallback;
import in.dragonbra.javasteam.steam.handlers.steamauthticket.SteamAuthTicket;
import in.dragonbra.javasteam.steam.handlers.steamauthticket.TicketInfo;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import java.io.Closeable;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * JavaSteam-backed session, logged in lazily by {@link com.threerings.froth.SteamAPI#init()}. A
 * stored refresh token signs in silently, else a QR code via {@link CredentialPrompt}; cancelling
 * continues with a web account. Android hosts call {@link CredentialPrompt#register} early; desktop
 * gets {@link SwingCredentialPrompt}.
 */
public final class SteamSession {

    private static final Logger log = Logger.getLogger(SteamSession.class.getName());

    public static final int SK_APPID = 99900;

    /**
     * Steam drops the CM WebSocket at ~64-69s of an unanswered poll (observed); a QR sign-in restarts
     * when it dies.
     */
    private static final long AUTH_WAIT_SECONDS = 60;

    /** Across every restart; finding a second device and scanning is slow. */
    private static final long QR_WAIT_SECONDS = 300;

    /** A slow connect must not eat the time the user needs to fetch their phone. */
    private static final long CONNECT_GRACE_SECONDS = 45;

    private static final long QR_POLL_SLICE_MS = 500;

    /** Each attempt lasts about a minute before Steam closes the connection. */
    private static final int QR_MAX_ATTEMPTS = 5;

    private static final long QR_RESTART_DELAY_MS = 2000;

    /**
     * Null if login fails or the user chose a web account. Not {@code synchronized}: the login can
     * block for {@link #QR_WAIT_SECONDS} and the game calls this from isLoggedOn(), so a class
     * monitor would freeze the client.
     */
    public static SteamSession get() {
        if (LOGIN_DONE.getCount() == 0) return INSTANCE;

        // A prompt or callback re-entering froth on the login thread must not wait on itself.
        if (Thread.currentThread() == LOGIN_THREAD) return INSTANCE;

        boolean mine;
        synchronized (SteamSession.class) {
            mine = !LOGIN_ATTEMPTED;
            LOGIN_ATTEMPTED = true;
            if (mine) LOGIN_THREAD = Thread.currentThread();
        }
        if (mine) {
            try {
                INSTANCE = login();
            } finally {
                LOGIN_THREAD = null;
                LOGIN_DONE.countDown();
            }
            return INSTANCE;
        }

        try {
            long waitStart = System.currentTimeMillis();
            log.info("[frenchpress] waiting for the in-flight Steam login");
            if (!LOGIN_DONE.await(QR_WAIT_SECONDS + CONNECT_GRACE_SECONDS + 30, TimeUnit.SECONDS)) {
                log.warning("[frenchpress] timed out waiting for the in-flight Steam login");
            } else {
                log.info("[frenchpress] in-flight login finished after "
                        + (System.currentTimeMillis() - waitStart)
                        + " ms");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
        return INSTANCE;
    }

    /**
     * Set by the bootstrap when its pre-game sign-in was cancelled or failed, so the game does not
     * ask again.
     */
    private static final boolean SIGN_IN_DECLINED = Boolean.getBoolean("frenchpress.signInDeclined");

    /** Null if Steam never answered. */
    private static volatile EResult lastLogonFailure;

    /** Only an answer from Steam that the token itself is no good justifies deleting it. */
    static boolean isDefinitiveRejection(EResult result) {
        return result == EResult.InvalidPassword
                || result == EResult.AccessDenied
                || result == EResult.Expired
                || result == EResult.Revoked
                || result == EResult.AccountDisabled;
    }

    private static SteamSession login() {
        // JavaSteam names some transformations the BC way (CryptoHelper.SEC_PROV); our no-BC shim must
        // be registered first.
        FrenchpressJceProvider.ensureRegistered();

        CredentialStore store = CredentialStore.resolve();

        StoredCreds saved = StoredCreds.parse(store.load());
        if (saved != null) {
            log.info("[frenchpress] trying stored refresh token (account len=" + saved.account.length() + ")");
            SteamSession s;
            setKeepAlive(true);
            try {
                s = attempt(store, saved, null, 0, null).session;
            } finally {
                setKeepAlive(false);
            }
            if (s != null) return s;
            if (!isDefinitiveRejection(lastLogonFailure)) {
                // Offline or slow says nothing about the token; clearing it deleted good logins when the
                // network blinked.
                log.warning("[frenchpress] stored token not used this time (" + lastLogonFailure + "); keeping it");
                emitLaunchStatus("Steam sign-in did not complete; continuing without Steam");
                return null;
            }
            log.info("[frenchpress] stored token rejected; clearing and falling back to a QR sign-in");
            store.clear();
        }

        if (SIGN_IN_DECLINED) {
            log.info("[frenchpress] sign-in was already declined or failed before launch; "
                    + "continuing without Steam");
            return null;
        }
        CredentialPrompt prompt = CredentialPrompt.resolve();
        if (prompt == null) {
            log.warning("[frenchpress] no stored token and no sign-in UI available; " + "Steam auth will not proceed");
            return null;
        }
        return signInWithQr(store, prompt);
    }

    private static SteamSession signInWithQr(CredentialStore store, CredentialPrompt prompt) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(QR_WAIT_SECONDS);
        // Android kills the host when the user tabs out to approve, aborting the poll. Keep-alive must
        // be on before
        // the first prompt and off on every exit, but not between restarts (a backgrounded launcher
        // could die there).
        setKeepAlive(true);
        try {
            int qrAttempts = 0;
            while (qrAttempts < QR_MAX_ATTEMPTS) {
                if (prompt.isPasswordSignInRequested()) {
                    PasswordResult r = signInWithPassword(store, prompt);
                    if (r.session != null) return r.session;
                    if (!r.backToQr) break;
                    // Typing time is not the code's: it gets its whole budget back.
                    deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(QR_WAIT_SECONDS);
                    qrAttempts = 0;
                    continue;
                }
                qrAttempts++;
                Attempt a = attempt(store, null, prompt, deadline, null);
                if (a.session != null) return a.session;
                if (a.approved != null) {
                    SteamSession s = logOnAgain(store, a.approved, prompt, deadline);
                    if (s != null) return s;
                    if (store.load() != null) break; // kept for the next launch
                    continue;
                }
                if (a.password) continue;
                if (!a.restart || prompt.isSignInCancelled() || System.nanoTime() >= deadline) break;
                log.info("[frenchpress] sign-in connection dropped before approval; starting a new QR code ("
                        + qrAttempts
                        + "/"
                        + QR_MAX_ATTEMPTS
                        + ")");
                // Grows, so a phone that is briefly offline does not spend every code at once.
                Thread.sleep(QR_RESTART_DELAY_MS * qrAttempts);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } finally {
            setKeepAlive(false);
            try {
                prompt.hideSignIn();
            } catch (Throwable t) {
                log.log(Level.WARNING, "[frenchpress] hiding the sign-in UI failed", t);
            }
        }
        // Cancel means a web account, even if the sign-in was approved just before it.
        if (prompt.isSignInCancelled()) store.clear();
        emitLaunchStatus("Steam sign-in did not complete; continuing without Steam");
        return null;
    }

    /** Retries a logon cut off after the user approved it, rather than asking again; clears a refused token. */
    private static SteamSession logOnAgain(
            CredentialStore store, StoredCreds approved, CredentialPrompt prompt, long deadlineNanos)
            throws InterruptedException {
        for (int n = 1; n <= QR_MAX_ATTEMPTS; n++) {
            if (isDefinitiveRejection(lastLogonFailure)
                    || prompt.isSignInCancelled()
                    || System.nanoTime() >= deadlineNanos) break;
            Thread.sleep(QR_RESTART_DELAY_MS * n);
            SteamSession s = attempt(store, approved, null, 0, null).session;
            if (s != null) return s;
        }
        // Steam answered and refused, so a kept token could hide the QR code for good; only silence keeps it.
        if (lastLogonFailure != null) store.clear();
        return null;
    }

    private static final class PasswordResult {
        final SteamSession session;
        final boolean backToQr;

        PasswordResult(SteamSession session, boolean backToQr) {
            this.session = session;
            this.backToQr = backToQr;
        }
    }

    /**
     * Nothing connects until submit (typing must not race Steam's idle timeout); only the refresh
     * token is stored.
     */
    private static PasswordResult signInWithPassword(CredentialStore store, CredentialPrompt prompt)
            throws InterruptedException {
        String failure = null;
        while (true) {
            try {
                prompt.showCredentialsForm(failure);
            } catch (Throwable t) {
                log.log(Level.WARNING, "[frenchpress] showing the credentials form failed", t);
            }
            String[] creds = awaitCredentials(prompt);
            if (creds == null) return new PasswordResult(null, !prompt.isSignInCancelled());

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(QR_WAIT_SECONDS);
            Attempt a = null;
            for (int n = 1; n <= QR_MAX_ATTEMPTS; n++) {
                a = attempt(store, null, prompt, deadline, creds);
                if (a.session != null
                        || a.approved != null
                        || !a.restart
                        || prompt.isSignInCancelled()
                        || System.nanoTime() >= deadline) break;
                Thread.sleep(QR_RESTART_DELAY_MS * n);
            }
            creds[0] = null;
            creds[1] = null;
            if (a.session != null) return new PasswordResult(a.session, false);
            if (a.approved != null) {
                SteamSession s = logOnAgain(store, a.approved, prompt, deadline);
                if (s != null || store.load() != null) return new PasswordResult(s, false);
            }
            if (prompt.isSignInCancelled()) return new PasswordResult(null, false);
            if (!prompt.isPasswordSignInRequested()) return new PasswordResult(null, true);
            failure = a.failure != null ? a.failure : "other";
        }
    }

    private static String[] awaitCredentials(CredentialPrompt prompt) throws InterruptedException {
        while (!prompt.isSignInCancelled() && prompt.isPasswordSignInRequested()) {
            String[] c = prompt.takeCredentials();
            if (c != null && c.length == 2 && c[0] != null && !c[0].isEmpty() && c[1] != null && !c[1].isEmpty()) {
                return new String[] {c[0], c[1]};
            }
            Thread.sleep(QR_POLL_SLICE_MS / 2);
        }
        return null;
    }

    private static final class Attempt {
        final SteamSession session; // non-null on success
        final boolean restart; // a QR sign-in lost its connection before the user approved
        final boolean password; // the user asked for a username and password while the QR code was up
        final String failure; // why a username/password sign-in was refused, else null
        final StoredCreds approved; // approved by the user but the logon did not finish, else null

        Attempt(SteamSession session, boolean restart, boolean password, String failure) {
            this(session, restart, password, failure, null);
        }

        Attempt(SteamSession session, boolean restart, boolean password, String failure, StoredCreds approved) {
            this.approved = approved;
            this.session = session;
            this.restart = restart;
            this.password = password;
            this.failure = failure;
        }
    }

    static final class SignInAborted extends Exception {
        final boolean cancelled;

        SignInAborted(boolean cancelled) {
            super(cancelled ? "cancelled" : "timed out");
            this.cancelled = cancelled;
        }
    }

    static <T> T awaitCancellable(CompletableFuture<T> future, BooleanSupplier cancelled, long deadlineNanos)
            throws Exception {
        while (true) {
            if (cancelled.getAsBoolean()) {
                future.cancel(true);
                throw new SignInAborted(true);
            }
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0) {
                future.cancel(true);
                throw new SignInAborted(false);
            }
            try {
                return future.get(Math.min(QR_POLL_SLICE_MS, remainingMs), TimeUnit.MILLISECONDS);
            } catch (TimeoutException slice) {
            }
        }
    }

    /**
     * One connect+logon: token path if {@code saved}, else QR, or {@code creds} ({username,
     * password}) with Guard via the prompt.
     */
    private static Attempt attempt(
            CredentialStore store, StoredCreds saved, CredentialPrompt prompt, long deadlineNanos, String[] creds) {
        SteamClient client = new SteamClient();
        CallbackManager manager = new CallbackManager(client);
        SteamUser steamUser = client.getHandler(SteamUser.class);
        SteamAuthTicket authTicket = client.getHandler(SteamAuthTicket.class);
        if (steamUser == null || authTicket == null) {
            log.severe("[frenchpress] JavaSteam handlers unavailable; aborting login");
            try {
                client.disconnect();
            } catch (Exception ignored) {
            }
            return new Attempt(null, false, false, null);
        }

        SteamSession session = new SteamSession(client, manager, steamUser, authTicket);
        lastLogonFailure = null;
        // The disconnect callback lives as long as the game, so it must not capture the token.
        final boolean fresh = saved == null;
        CountDownLatch done = new CountDownLatch(1);
        final boolean[] ok = {false};
        final boolean[] restart = {false};
        final boolean[] password = {false};
        final String[] failure = {null};
        final StoredCreds[] approved = {null};
        // Only read once a prompt exists, never on the token path.
        // Set when this attempt returns, so a Guard-code poller it started cannot outlive it and take
        // the next attempt's code.
        final java.util.concurrent.atomic.AtomicBoolean ended = new java.util.concurrent.atomic.AtomicBoolean();
        final BooleanSupplier abort = creds != null
                ? () -> ended.get() || prompt.isSignInCancelled() || !prompt.isPasswordSignInRequested()
                : () -> ended.get() || prompt.isSignInCancelled() || prompt.isPasswordSignInRequested();

        Closeable onConnected = manager.subscribe(ConnectedCallback.class, cb -> {
            try {
                if (saved != null) {
                    log.info("[frenchpress] ConnectedCallback; logging on with stored token");
                    LogOnDetails logon = new LogOnDetails();
                    logon.setUsername(saved.account);
                    logon.setAccessToken(saved.refreshToken);
                    steamUser.logOn(logon);
                    return;
                }

                AuthSessionDetails details = new AuthSessionDetails();
                details.deviceFriendlyName = "Spiral Knights";
                details.persistentSession = true;

                AuthPollResult poll;
                if (creds != null) {
                    log.info("[frenchpress] ConnectedCallback fired; starting username/password sign-in");
                    details.username = creds[0];
                    details.password = creds[1];
                    details.authenticator = new PromptAuthenticator(prompt, abort);
                    // Bounded: runs on the callback pump thread.
                    CredentialsAuthSession credSession = client.getAuthentication()
                            .beginAuthSessionViaCredentials(details)
                            .get(AUTH_WAIT_SECONDS, TimeUnit.SECONDS);
                    emitLaunchStatus("Signing in to Steam…");
                    poll = awaitCancellable(credSession.pollingWaitForResult(), abort, deadlineNanos);
                } else {
                    log.info("[frenchpress] ConnectedCallback fired; starting QR sign-in");
                    // Bounded: an unbounded get() pins the callback pump thread forever if Steam never
                    // answers.
                    QrAuthSession qr = client.getAuthentication()
                            .beginAuthSessionViaQR(details)
                            .get(AUTH_WAIT_SECONDS, TimeUnit.SECONDS);
                    showChallenge(prompt, qr.getChallengeUrl());
                    qr.setChallengeUrlChanged(changed -> showChallenge(prompt, changed.getChallengeUrl()));
                    emitLaunchStatus("Waiting for Steam sign-in…");
                    poll = awaitCancellable(qr.pollingWaitForResult(), abort, deadlineNanos);
                }

                approved[0] = new StoredCreds(poll.getAccountName(), poll.getRefreshToken());
                // Saved before the logon, so a dropped connection cannot lose an approved sign-in.
                store.save(approved[0].serialize());
                log.info("[frenchpress] persisted refresh token for future launches");

                LogOnDetails logon = new LogOnDetails();
                logon.setUsername(poll.getAccountName());
                logon.setAccessToken(poll.getRefreshToken());
                steamUser.logOn(logon);
            } catch (SignInAborted e) {
                log.info("[frenchpress] " + (creds != null ? "password" : "QR") + " sign-in " + e.getMessage());
                // A switch to the form, not a failure.
                password[0] = creds == null && !prompt.isSignInCancelled() && prompt.isPasswordSignInRequested();
                done.countDown();
            } catch (CancellationException e) {
                // Steam closes an unanswered poll after about a minute: replace the code.
                log.info("[frenchpress] Steam closed the sign-in connection");
                restart[0] = saved == null;
                done.countDown();
            } catch (Throwable e) {
                EResult refused = creds != null ? authResult(e) : null;
                if (refused != null) {
                    // Steam answered: the user's to fix.
                    log.info("[frenchpress] username/password sign-in refused: " + refused);
                    failure[0] = refused == EResult.InvalidPassword ? "password" : refused.name();
                } else {
                    log.log(Level.SEVERE, "[frenchpress] auth flow failed:", e);
                    // Another code helps after a dead connection or expired challenge; the token path has
                    // nothing to retry.
                    restart[0] = saved == null;
                }
                done.countDown();
            }
        });

        Closeable onLoggedOn = manager.subscribe(LoggedOnCallback.class, cb -> {
            log.info("[frenchpress] LoggedOnCallback result=" + cb.getResult());
            if (cb.getResult() != EResult.OK) {
                lastLogonFailure = cb.getResult();
                log.severe("[frenchpress] logon failed: " + cb.getResult() + " / " + cb.getExtendedResult());
                done.countDown();
                return;
            }
            emitLaunchStatus("Signed in to Steam");
            session.steamId =
                    cb.getClientSteamID() != null ? cb.getClientSteamID().convertToUInt64() : 0L;
            ok[0] = true;
            done.countDown();
        });

        manager.subscribe(DisconnectedCallback.class, cb -> {
            log.info("[frenchpress] DisconnectedCallback userInitiated=" + cb.isUserInitiated());
            if (done.getCount() > 0) {
                // A connection lost mid sign-in is worth another code, like a failed auth flow.
                if (!cb.isUserInitiated()) restart[0] = fresh;
                done.countDown();
            }
        });

        ExecutorService pumpExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "frenchpress-steam-callbacks");
            t.setDaemon(true);
            return t;
        });
        session.pumpExecutor = pumpExecutor;
        pumpExecutor.submit(() -> {
            // The Future is discarded: an escaping exception would leave the caller waiting out the
            // timeout.
            try {
                while (session.running) {
                    manager.runWaitCallbacks(1000L);
                }
            } catch (Throwable t) {
                // disconnect() ends the pump by interrupting it: not a failure.
                if (session.running) log.log(Level.SEVERE, "[frenchpress] callback pump died", t);
                done.countDown();
            }
        });

        log.info("[frenchpress] connecting to Steam...");
        // The overlay would keep getdown's last text for the whole login.
        emitLaunchStatus("Connecting to Steam…");
        try {
            client.connect();
            long waitSeconds = saved != null
                    ? AUTH_WAIT_SECONDS + CONNECT_GRACE_SECONDS
                    : TimeUnit.NANOSECONDS.toSeconds(Math.max(0, deadlineNanos - System.nanoTime()))
                            + CONNECT_GRACE_SECONDS;
            if (!done.await(waitSeconds, TimeUnit.SECONDS)) {
                log.warning("[frenchpress] login timed out after " + waitSeconds + "s");
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            // connect() can throw unchecked (CM list, network): fall through to disconnect() so the pump
            // thread does not leak.
            log.log(Level.WARNING, "[frenchpress] connect failed", e);
        }
        ended.set(true);
        // The pump runs on for the whole game: left subscribed, these keep the token reachable and a later
        // reconnect would raise the sign-in screen over it.
        try {
            onConnected.close();
            onLoggedOn.close();
        } catch (IOException e) {
            log.log(Level.WARNING, "[frenchpress] could not drop the sign-in callbacks", e);
        }
        StoredCreds unfinished = approved[0];
        approved[0] = null;

        if (!ok[0]) {
            log.warning("[frenchpress] attempt() returning null (auth not OK)");
            session.disconnect();
            return new Attempt(null, restart[0], password[0], failure[0], unfinished);
        }
        log.info("[frenchpress] attempt() returning session; steamID=" + session.steamId);
        return new Attempt(session, false, false, null);
    }

    /** Runs on JavaSteam's threads: must not throw. */
    private static void showChallenge(CredentialPrompt prompt, String url) {
        try {
            prompt.showSignIn(url, QrCode.encode(url));
        } catch (Throwable t) {
            log.log(Level.SEVERE, "[frenchpress] could not show the sign-in QR code", t);
        }
    }

    static EResult authResult(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof AuthenticationException) return ((AuthenticationException) c).getResult();
        }
        return null;
    }

    /**
     * Always a code, never an in-app confirmation (the user would have to switch apps); waits on its
     * own thread, as JavaSteam asks from its poll.
     */
    private static final class PromptAuthenticator implements IAuthenticator {
        private final CredentialPrompt prompt;
        private final BooleanSupplier abort;

        PromptAuthenticator(CredentialPrompt prompt, BooleanSupplier abort) {
            this.prompt = prompt;
            this.abort = abort;
        }

        @Override
        public CompletableFuture<String> getDeviceCode(boolean previousCodeWasIncorrect) {
            return ask(false, null, previousCodeWasIncorrect);
        }

        @Override
        public CompletableFuture<String> getEmailCode(String email, boolean previousCodeWasIncorrect) {
            return ask(true, email, previousCodeWasIncorrect);
        }

        @Override
        public CompletableFuture<Boolean> acceptDeviceConfirmation() {
            return CompletableFuture.completedFuture(false);
        }

        private CompletableFuture<String> ask(boolean email, String hint, boolean wrong) {
            CompletableFuture<String> result = new CompletableFuture<>();
            Thread t = new Thread(
                    () -> {
                        try {
                            prompt.showGuardCodeForm(email, hint, wrong);
                            while (!result.isDone()) {
                                if (abort.getAsBoolean()) {
                                    result.completeExceptionally(new CancellationException());
                                    return;
                                }
                                String code = prompt.takeGuardCode();
                                if (code != null && !code.trim().isEmpty()) {
                                    result.complete(code.trim());
                                    return;
                                }
                                Thread.sleep(QR_POLL_SLICE_MS / 2);
                            }
                        } catch (Throwable e) {
                            result.completeExceptionally(e);
                        }
                    },
                    "frenchpress-guard-code");
            t.setDaemon(true);
            t.start();
            return result;
        }
    }

    /**
     * Reflects onto the system-loader SkBootstrap (the one with registered natives), like {@link
     * #emitLaunchStatus}; no-op off Android.
     */
    private static void setKeepAlive(boolean active) {
        try {
            Class<?> sysBoot = Class.forName(
                    "com.skarm.launcher.bootstrap.SkBootstrap", false, ClassLoader.getSystemClassLoader());
            Method m = sysBoot.getDeclaredMethod("nativeSteamKeepAlive", boolean.class);
            try {
                m.setAccessible(true);
                m.invoke(null, active);
            } finally {
                m.setAccessible(false);
            }
        } catch (Throwable t) {
            log.log(Level.WARNING, "[frenchpress] keep-alive bridge unavailable", t);
        }
    }

    private static void emitLaunchStatus(String message) {
        try {
            Class<?> sysBoot = Class.forName(
                    "com.skarm.launcher.bootstrap.SkBootstrap", false, ClassLoader.getSystemClassLoader());
            Method nativeLaunchStatus = sysBoot.getDeclaredMethod("nativeLaunchStatus", String.class);
            try {
                nativeLaunchStatus.setAccessible(true);
                nativeLaunchStatus.invoke(null, message);
            } finally {
                nativeLaunchStatus.setAccessible(false);
            }
        } catch (Throwable t) {
            log.log(Level.WARNING, "[frenchpress] launch-status bridge unavailable", t);
        }
    }

    static final class StoredCreds {
        final String account;
        final String refreshToken;

        StoredCreds(String account, String refreshToken) {
            this.account = account;
            this.refreshToken = refreshToken;
        }

        String serialize() {
            Properties p = new Properties();
            if (account != null) p.setProperty("account", account);
            if (refreshToken != null) p.setProperty("refreshToken", refreshToken);
            StringWriter w = new StringWriter();
            try {
                p.store(w, "frenchpress steam credentials");
            } catch (Exception e) {
                return "";
            }
            return w.toString();
        }

        /** Reads the stored blob; a {@code guardData} entry written by older versions is ignored. */
        static StoredCreds parse(String blob) {
            if (blob == null || blob.isBlank()) return null;
            Properties p = new Properties();
            try {
                p.load(new StringReader(blob));
            } catch (Exception e) {
                return null;
            }
            String acct = p.getProperty("account");
            String tok = p.getProperty("refreshToken");
            if (acct == null || acct.isEmpty() || tok == null || tok.isEmpty()) return null;
            return new StoredCreds(acct, tok);
        }
    }

    private SteamSession(SteamClient client, CallbackManager manager, SteamUser steamUser, SteamAuthTicket authTicket) {
        this.client = client;
        this.manager = manager;
        this.steamUser = steamUser;
        this.authTicket = authTicket;
    }

    public long steamID() {
        return steamId;
    }

    public String personaName() {
        return "Player";
    }

    /** Returns the ticket handle, or 0 on failure with {@code out} untouched. */
    public int getAuthSessionTicket(ByteBuffer out) {
        if (out == null) {
            log.severe("[frenchpress] getAuthSessionTicket called with a null buffer");
            return 0;
        }
        // The connection does not survive a network change; the stored token reopens it without any UI.
        SteamSession live = client.isConnected() ? this : reconnect();
        return live != null ? live.issueTicket(out) : 0;
    }

    private static synchronized SteamSession reconnect() {
        SteamSession current = INSTANCE;
        if (current.client.isConnected()) return current;
        CredentialStore store = CredentialStore.resolve();
        StoredCreds saved = StoredCreds.parse(store.load());
        if (saved == null) return null;
        log.info("[frenchpress] Steam connection lost; signing in again with the stored token");
        SteamSession next = attempt(store, saved, null, 0, null).session;
        if (next != null) {
            INSTANCE = next;
            current.disconnect();
        }
        return next;
    }

    private int issueTicket(ByteBuffer out) {
        TicketInfo info = null;
        try {
            info = fetchTicket();
            byte[] bytes = info.getTicket();
            if (bytes == null) {
                log.severe("[frenchpress] Steam returned an empty auth ticket");
                info.close();
                return 0;
            }
            // Capacity: the write starts with clear(), so remaining() would reject a buffer that fits.
            if (bytes.length > out.capacity()) {
                log.severe("[frenchpress] auth ticket is "
                        + bytes.length
                        + " bytes but the buffer holds "
                        + out.capacity());
                info.close();
                return 0;
            }
            int handle = NEXT_HANDLE.getAndIncrement();
            synchronized (tickets) {
                tickets.put(handle, info);
            }
            ByteBuffer dst = out.order(ByteOrder.LITTLE_ENDIAN);
            dst.clear();
            dst.put(bytes);
            dst.flip();
            // Logged on success too: silence would be ambiguous with "never called".
            log.info("[frenchpress] auth ticket issued [handle="
                    + handle
                    + ", bytes="
                    + bytes.length
                    + ", capacity="
                    + out.capacity()
                    + "]");
            return handle;
        } catch (Exception e) {
            log.log(Level.SEVERE, "[frenchpress] getAuthSessionTicket failed", e);
            // Else the ticket stays live Steam-side, untracked.
            if (info != null) {
                try {
                    info.close();
                } catch (Exception ignored) {
                }
            }
            return 0;
        }
    }

    /** AccessDenied usually means the free-to-play app was never added to the account: grant it and retry once. */
    private TicketInfo fetchTicket() throws Exception {
        try {
            return authTicket.getAuthSessionTicket(SK_APPID).get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            if (!String.valueOf(e).contains("AccessDenied") || !requestFreeLicense()) {
                throw e;
            }
            return authTicket.getAuthSessionTicket(SK_APPID).get(30, TimeUnit.SECONDS);
        }
    }

    private boolean requestFreeLicense() {
        SteamApps apps = client.getHandler(SteamApps.class);
        if (apps == null) {
            return false;
        }
        try {
            FreeLicenseCallback cb = apps.requestFreeLicense(SK_APPID).toFuture().get(30, TimeUnit.SECONDS);
            boolean ok = cb.getResult() == EResult.OK && cb.getGrantedApps().contains(SK_APPID);
            log.info("[frenchpress] free license request for " + SK_APPID + ": " + cb.getResult() + ", granted=" + ok);
            return ok;
        } catch (Exception e) {
            log.log(Level.WARNING, "[frenchpress] free license request failed", e);
            return false;
        }
    }

    public void cancelAuthTicket(int handle) {
        TicketInfo info;
        synchronized (tickets) {
            info = tickets.remove(handle);
        }
        if (info != null) info.close();
    }

    public void disconnect() {
        running = false;
        // Tickets the game never handed back would stay live Steam-side.
        synchronized (tickets) {
            for (TicketInfo info : tickets.values()) {
                try {
                    info.close();
                } catch (Exception e) {
                    log.log(Level.WARNING, "[frenchpress] failed to close auth ticket", e);
                }
            }
            tickets.clear();
        }
        if (pumpExecutor != null) {
            pumpExecutor.shutdownNow();
        }
        try {
            client.disconnect();
        } catch (Exception e) {
            log.log(Level.WARNING, "Error disconnecting Steam client", e);
        }
    }

    private final SteamClient client;
    private final CallbackManager manager;
    private final SteamUser steamUser;
    private final SteamAuthTicket authTicket;
    private final Map<Integer, TicketInfo> tickets = new HashMap<>();
    private volatile long steamId;
    private volatile boolean running = true;
    // Written by the login thread, read by whichever thread calls disconnect().
    private volatile ExecutorService pumpExecutor;

    private static final AtomicInteger NEXT_HANDLE = new AtomicInteger(1);
    private static volatile SteamSession INSTANCE;
    private static volatile boolean LOGIN_ATTEMPTED;
    private static final CountDownLatch LOGIN_DONE = new CountDownLatch(1);
    private static volatile Thread LOGIN_THREAD;
}

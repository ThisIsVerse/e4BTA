package link.e4steam.steam;

import link.e4steam.E4steamClient;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** One Steam tunnel exposing a local BTA dedicated server. */
public final class SteamSession {
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long[] RETRY_DELAYS_MILLIS = {5_000, 15_000, 30_000, 60_000, 120_000, 300_000};
    private static final int LOBBY_ATTEMPTS_BEFORE_RESTART = 3;
    private final Object lock = new Object();
    private final int localPort;
    private final SteamAccessMode accessMode;
    private final byte[] inviteToken = new byte[SteamAddress.TOKEN_LENGTH];
    private final AtomicBoolean startRequested = new AtomicBoolean();

    public volatile State state = State.STARTING;
    public volatile Throwable failureCause;
    private volatile SteamAddress address;
    private volatile long nextRetryAtMillis;
    private SteamRuntime.Activity activity;
    private long generation;
    private int failedAttempts;

    public SteamSession(int localPort, SteamAccessMode accessMode) {
        if (localPort < 1 || localPort > 65535) {
            throw new IllegalArgumentException("Invalid BTA server port: " + localPort);
        }
        this.localPort = localPort;
        this.accessMode = Objects.requireNonNull(accessMode, "accessMode");
        RANDOM.nextBytes(inviteToken);
    }

    public int localPort() { return localPort; }
    public SteamAddress address() { return address; }
    public SteamAccessMode accessMode() { return accessMode; }

    public void startAsync() {
        if (!startRequested.compareAndSet(false, true)) return;
        long current;
        synchronized (lock) {
            current = generation;
        }
        launch(() -> start(current), "e4bta-host-start");
    }

    public boolean restart() {
        SteamRuntime.Activity oldActivity;
        long current;
        synchronized (lock) {
            if (state == State.STOPPED || state == State.STOPPING) return false;
            startRequested.set(true);
            SteamRuntime.get().stopHosting(this);
            oldActivity = activity;
            activity = null;
            failedAttempts = 0;
            failureCause = null;
            nextRetryAtMillis = 0;
            state = State.STARTING;
            current = ++generation;
        }
        if (oldActivity != null) oldActivity.close();
        E4steamClient.LOGGER.info("Restarting the BTA Steam tunnel");
        launch(() -> start(current), "e4bta-host-start");
        return true;
    }

    public String describe() {
        State current = state;
        StringBuilder text = new StringBuilder("Steam tunnel: ").append(current.name().toLowerCase());
        SteamAddress shared = address;
        if (shared != null && current == State.STARTED) {
            text.append(" as ").append(shared.inviteString());
        }
        long retryAt = nextRetryAtMillis;
        if (retryAt > 0 && (current == State.RECONNECTING || current == State.RESTARTING)) {
            long seconds = Math.max(0, (retryAt - System.currentTimeMillis() + 999) / 1000);
            text.append(", next try in ").append(seconds).append("s");
        }
        Throwable cause = failureCause;
        if (cause != null && current != State.STARTED) {
            text.append(" (").append(reason(cause)).append(")");
        }
        return text.toString();
    }

    public CompletableFuture<Void> openInviteOverlayAsync() {
        if (state != State.STARTED) {
            return CompletableFuture.failedFuture(new IllegalStateException("Steam host is not ready"));
        }
        try {
            return SteamRuntime.get().openHostInviteOverlay(this);
        } catch (Throwable throwable) {
            return CompletableFuture.failedFuture(throwable);
        }
    }

    public void stop() {
        SteamRuntime.Activity oldActivity;
        synchronized (lock) {
            if (state == State.STOPPED || state == State.STOPPING) return;
            state = State.STOPPING;
            generation++;
            nextRetryAtMillis = 0;
            SteamRuntime.get().stopHosting(this);
            oldActivity = activity;
            activity = null;
            state = State.STOPPED;
        }
        if (oldActivity != null) oldActivity.close();
    }

    private void start(long expected) {
        SteamRuntime runtime = SteamRuntime.get();
        try {
            SteamRuntime.Activity acquired = runtime.acquireActivity();
            synchronized (lock) {
                if (state != State.STARTING || generation != expected) {
                    acquired.close();
                    return;
                }
                activity = acquired;
            }
            runtime.awaitReady();
            SteamAddress created = new SteamAddress(runtime.steamIdValue(), inviteToken);
            CompletableFuture<Long> lobby;
            synchronized (lock) {
                if (state != State.STARTING || generation != expected) return;
                address = created;
                runtime.startHosting(this, localPort, 0, inviteToken, accessMode);
                lobby = runtime.createHostLobby(this, accessMode, created);
            }
            lobby.get(75, TimeUnit.SECONDS);
            boolean recovered;
            synchronized (lock) {
                if (state != State.STARTING || generation != expected) return;
                state = State.STARTED;
                recovered = failedAttempts > 0;
                failedAttempts = 0;
                failureCause = null;
                nextRetryAtMillis = 0;
            }
            if (recovered) {
                E4steamClient.LOGGER.info("Steam tunnel is back up: {} ({})", created.inviteString(), accessMode);
            } else {
                E4steamClient.LOGGER.info(
                        "Steam tunnel ready: local BTA server 127.0.0.1:{} is {} ({})",
                        localPort, created.inviteString(), accessMode);
            }
        } catch (Throwable throwable) {
            synchronized (lock) {
                if (generation != expected) return;
            }
            runtimeFailed(throwable);
        }
    }

    void runtimeFailed(Throwable throwable) {
        SteamRuntime.Activity oldActivity;
        boolean wasRunning;
        boolean retry;
        long delay = 0;
        long current = 0;
        synchronized (lock) {
            if (state == State.STOPPED || state == State.STOPPING
                    || state == State.RESTARTING || state == State.UNHEALTHY) return;
            wasRunning = state == State.STARTED || state == State.RECONNECTING;
            failureCause = throwable;
            retry = accessMode != SteamAccessMode.LOCAL_ONLY;
            state = retry ? State.RESTARTING : State.UNHEALTHY;
            SteamRuntime.get().stopHosting(this);
            oldActivity = activity;
            activity = null;
            if (retry) {
                delay = nextDelay();
                current = ++generation;
                nextRetryAtMillis = System.currentTimeMillis() + delay;
            }
        }
        if (oldActivity != null) oldActivity.close();
        if (!retry) {
            E4steamClient.LOGGER.error("Could not start the BTA Steam tunnel", throwable);
            return;
        }
        if (wasRunning) {
            E4steamClient.LOGGER.warn("Lost the BTA Steam tunnel ({}); restarting it in {}s",
                    reason(throwable), delay / 1000);
        } else {
            E4steamClient.LOGGER.warn("Could not start the BTA Steam tunnel ({}); trying again in {}s",
                    reason(throwable), delay / 1000);
        }
        E4steamClient.LOGGER.debug("Steam tunnel failure", throwable);
        long scheduled = current;
        retryLater(scheduled, delay, () -> {
            synchronized (lock) {
                if (state != State.RESTARTING || generation != scheduled) return;
                state = State.STARTING;
            }
            start(scheduled);
        });
    }

    void lobbyLost(String detail) {
        long current;
        synchronized (lock) {
            if (state != State.STARTED) return;
            state = State.RECONNECTING;
            failureCause = new IOException(detail);
            failedAttempts = 0;
            current = ++generation;
            nextRetryAtMillis = System.currentTimeMillis() + RETRY_DELAYS_MILLIS[0];
        }
        E4steamClient.LOGGER.warn("{}; opening a new lobby, connected players stay in", detail);
        retryLater(current, RETRY_DELAYS_MILLIS[0], () -> reopenLobby(current));
    }

    private void reopenLobby(long expected) {
        SteamRuntime runtime = SteamRuntime.get();
        try {
            CompletableFuture<Long> lobby;
            synchronized (lock) {
                if (state != State.RECONNECTING || generation != expected) return;
                if (!runtime.isHosting()) throw new IOException("Steam hosting stopped while the lobby was down");
                lobby = runtime.createHostLobby(this, accessMode, address);
            }
            lobby.get(75, TimeUnit.SECONDS);
            synchronized (lock) {
                if (state != State.RECONNECTING || generation != expected) return;
                state = State.STARTED;
                failedAttempts = 0;
                failureCause = null;
                nextRetryAtMillis = 0;
            }
            E4steamClient.LOGGER.info("Steam lobby is back up for {}", address.inviteString());
        } catch (Throwable throwable) {
            long delay;
            boolean giveUp;
            synchronized (lock) {
                if (state != State.RECONNECTING || generation != expected) return;
                failureCause = throwable;
                giveUp = failedAttempts + 1 >= LOBBY_ATTEMPTS_BEFORE_RESTART;
                delay = giveUp ? 0 : nextDelay();
                nextRetryAtMillis = giveUp ? 0 : System.currentTimeMillis() + delay;
            }
            if (giveUp) {
                runtimeFailed(throwable);
                return;
            }
            E4steamClient.LOGGER.warn("Could not reopen the Steam lobby ({}); trying again in {}s",
                    reason(throwable), delay / 1000);
            retryLater(expected, delay, () -> reopenLobby(expected));
        }
    }

    private long nextDelay() {
        int index = Math.min(failedAttempts, RETRY_DELAYS_MILLIS.length - 1);
        failedAttempts++;
        return RETRY_DELAYS_MILLIS[index];
    }

    private void retryLater(long expected, long delay, Runnable action) {
        launch(() -> {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                return;
            }
            synchronized (lock) {
                if (generation != expected) return;
            }
            action.run();
        }, "e4bta-host-retry");
    }

    private static void launch(Runnable action, String name) {
        Thread thread = new Thread(action, name);
        thread.setDaemon(true);
        thread.start();
    }

    private static String reason(Throwable throwable) {
        Throwable root = throwable;
        while ((root instanceof ExecutionException || root instanceof CompletionException) && root.getCause() != null) {
            root = root.getCause();
        }
        String message = root.getMessage();
        return message == null || message.isBlank() ? root.getClass().getSimpleName() : message;
    }

    public enum State { STARTING, STARTED, RECONNECTING, RESTARTING, UNHEALTHY, STOPPING, STOPPED }
}

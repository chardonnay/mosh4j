package org.mosh4j.core;

import org.mosh4j.terminal.StatefulAnsiRenderer;

import java.io.Closeable;
import java.util.Objects;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Terminal frontend wrapper around {@link MoshClientSession}.
 * <p>
 * It combines receive/polling with a stateful ANSI renderer and provides a
 * queue of terminal-ready ANSI frames that can be consumed by external UIs.
 */
public final class MoshTerminalFrontend implements Closeable {
    private static final Logger LOG = Logger.getLogger(MoshTerminalFrontend.class.getName());
    private static final String REMOTE_END = "";

    private final MoshClientSession session;
    private final StatefulAnsiRenderer renderer;
    private final LinkedBlockingQueue<String> renderedOutputQueue;
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile Thread receiveThread;
    private volatile boolean renderedRemoteClosed;

    /**
     * Signals a normal remote session end after pending terminal output is drained.
     * Extends InterruptedException so existing blocking-output integrations can
     * terminate their output loops without treating a remote logout as a failure.
     */
    public static final class SessionEndedException extends InterruptedException {
        private static final long serialVersionUID = 1L;

        public SessionEndedException() {
            super("Remote Mosh session ended");
        }
    }

    public MoshTerminalFrontend(MoshClientSession session) {
        this(session, new StatefulAnsiRenderer(), 256);
    }

    public MoshTerminalFrontend(MoshClientSession session, StatefulAnsiRenderer renderer, int queueCapacity) {
        this.session = Objects.requireNonNull(session, "session");
        this.renderer = Objects.requireNonNull(renderer, "renderer");
        this.renderedOutputQueue = new LinkedBlockingQueue<>(Math.max(8, queueCapacity));
    }

    /**
     * Start background receive loop. Call {@link #takeRenderedOutput(long)} or
     * {@link #pollRenderedOutput()} to consume rendered ANSI frames.
     */
    public void start() {
        if (running.getAndSet(true)) {
            return;
        }
        receiveThread = new Thread(this::receiveLoop, "mosh4j-frontend-receive");
        receiveThread.setDaemon(true);
        receiveThread.start();
    }

    /**
     * Poll once without background thread. Useful for single-threaded integrations.
     *
     * @return true if at least one datagram was processed
     */
    public boolean pollOnce() {
        if (!session.isRunning()) {
            signalRenderedRemoteEnd();
            return false;
        }
        boolean progressed = session.receiveOnce();
        if (progressed) {
            enqueueRenderedFrame();
        }
        signalRenderedRemoteEnd();
        return progressed;
    }

    /**
     * Request initial server wake-up packet.
     */
    public void sendInitialWakeUp() {
        session.sendInitialWakeUp();
    }

    /**
     * Send user input bytes to the remote mosh-server.
     */
    public void sendUserInput(byte[] bytes) {
        session.sendUserInput(bytes);
    }

    /**
     * Send terminal resize event to remote mosh-server.
     */
    public void sendResize(int width, int height) {
        session.sendResize(width, height);
    }

    /**
     * Send a protocol heartbeat (ack-only) without user keystroke bytes.
     */
    public void sendHeartbeat() {
        session.sendHeartbeat();
    }

    /**
     * Non-blocking output poll.
     *
     * @return rendered ANSI frame or null if none available
     */
    public String pollRenderedOutput() {
        String frame = renderedOutputQueue.poll();
        return REMOTE_END.equals(frame) ? null : frame;
    }

    /**
     * Blocking output poll with timeout.
     *
     * @return rendered ANSI frame or null on timeout
     * @throws SessionEndedException when the peer has ended the session and all frames are drained
     */
    public String takeRenderedOutput(long timeoutMs) throws InterruptedException {
        String frame = renderedRemoteClosed ? renderedOutputQueue.poll()
                : renderedOutputQueue.poll(Math.max(1, timeoutMs), TimeUnit.MILLISECONDS);
        if (frame == null && renderedRemoteClosed) {
            frame = renderedOutputQueue.poll();
            if (frame == null) {
                throw new SessionEndedException();
            }
        }
        if (REMOTE_END.equals(frame)) {
            throw new SessionEndedException();
        }
        return frame;
    }

    /**
     * Non-blocking poll for raw host byte chunks from the session.
     */
    public byte[] pollHostBytes() {
        return session.pollHostBytes();
    }

    /**
     * Blocking poll for raw host byte chunks from the session.
     * @throws SessionEndedException when the peer has ended the session and all host bytes are drained
     */
    public byte[] takeHostBytes(long timeoutMs) throws InterruptedException {
        byte[] chunk = session.takeHostBytes(timeoutMs);
        if (chunk == null && session.isRemoteClosed()) {
            chunk = session.pollHostBytes();
            if (chunk == null) {
                throw new SessionEndedException();
            }
        }
        return chunk;
    }

    /**
     * Number of queued rendered frames waiting for consumption.
     */
    public int pendingFrames() {
        int size = renderedOutputQueue.size();
        return renderedRemoteClosed && renderedOutputQueue.contains(REMOTE_END)
                ? Math.max(0, size - 1) : size;
    }

    /**
     * Returns true while frontend loop is running.
     */
    public boolean isRunning() {
        return running.get() && session.isRunning();
    }

    /**
     * Stop frontend loop and close underlying session.
     */
    @Override
    public void close() {
        running.set(false);
        Thread thread = receiveThread;
        receiveThread = null;
        if (thread != null) {
            thread.interrupt();
        }
        session.close();
    }

    private void receiveLoop() {
        try {
            while (running.get() && session.isRunning()) {
                try {
                    pollOnce();
                } catch (Throwable t) {
                    // Keep frontend alive across transient network/runtime faults.
                    if (!running.get() || !session.isRunning()) {
                        break;
                    }
                    LOG.log(Level.FINE, "Transient receive-loop failure, continuing", t);
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } finally {
            running.set(false);
            signalRenderedRemoteEnd();
        }
    }

    private void signalRenderedRemoteEnd() {
        if (session.isRemoteClosed() && !renderedRemoteClosed) {
            renderedRemoteClosed = true;
            renderedOutputQueue.offer(REMOTE_END);
        }
    }

    private void enqueueRenderedFrame() {
        String frame = renderer.render(session.getFramebuffer());
        if (frame == null || frame.isEmpty()) {
            return;
        }
        if (!renderedOutputQueue.offer(frame)) {
            renderedOutputQueue.poll();
            renderedOutputQueue.offer(frame);
        }
    }
}

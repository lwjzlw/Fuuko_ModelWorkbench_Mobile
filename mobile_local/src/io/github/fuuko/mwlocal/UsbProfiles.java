package io.github.fuuko.mwlocal;

import android.net.Credentials;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.system.Os;
import android.system.OsConstants;

import org.json.JSONArray;
import org.json.JSONTokener;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Timer;
import java.util.TimerTask;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** One user-initiated import over an adb-forwarded abstract Unix socket. */
final class UsbProfiles implements AutoCloseable {
    private static final String ADDRESS = "mw.mobile.profiles.v1";
    private static final byte[] PROOF = "MW/phone-proof/v1".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] INFO = "MW/phone-profiles/v1".getBytes(StandardCharsets.US_ASCII);
    private static final long TIMEOUT_NS = 90_000_000_000L;
    private LocalServerSocket listener;
    private LocalSocket peer;
    private Timer watchdog;
    private AtomicBoolean cancel;
    private long deadline;
    private boolean closed, ready;

    private static IOException failure() {
        // Never propagate JSON, provider, socket or keystore exception text to the UI.
        return new IOException("未完成电脑配置接收，请检查连接和配对后重试");
    }

    private synchronized void check() throws IOException {
        if (closed || cancel.get() || Thread.currentThread().isInterrupted()
                || System.nanoTime() - deadline >= 0) throw failure();
    }

    private synchronized LocalServerSocket start(AtomicBoolean stopped) throws IOException {
        if (closed || cancel != null) throw failure();
        cancel = stopped;
        deadline = System.nanoTime() + TIMEOUT_NS;
        check();
        listener = new LocalServerSocket(ADDRESS);
        watchdog = new Timer("MW USB import", true);
        watchdog.schedule(new TimerTask() {
            @Override public void run() {
                if (stopped.get() || System.nanoTime() - deadline >= 0) close();
            }
        }, 200, 200);
        return listener;
    }

    /** Run on a worker. Retain the accepted peer only until the caller commits or cancels. */
    JSONArray receive(String pairedToken, AtomicBoolean stopped) throws IOException {
        boolean handoff = false;
        try {
            if (pairedToken == null || pairedToken.length() < 32 || stopped == null) throw failure();
            LocalSocket socket = start(stopped).accept();
            synchronized (this) {
                if (closed) { socket.close(); throw failure(); }
                peer = socket;
                listener.close();
                listener = null;
                check();
            }
            Credentials credentials = socket.getPeerCredentials();
            if (credentials == null || (credentials.getUid() != 2000 && credentials.getUid() != 0))
                throw failure();
            socket.setSoTimeout(90_000);
            JSONArray result = exchange(socket, pairedToken);
            synchronized (this) {
                check();
                ready = handoff = true;
            }
            return result;
        } catch (Exception ignored) {
            throw failure();
        } finally {
            if (!handoff) close();
        }
    }

    private static byte[] hmac(byte[] key, byte[]... parts) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        for (byte[] part : parts) mac.update(part);
        return mac.doFinal();
    }

    private JSONArray exchange(LocalSocket socket, String pairedToken) throws Exception {
        DataInputStream in = new DataInputStream(socket.getInputStream());
        OutputStream out = socket.getOutputStream();
        byte[] challenges = new byte[64];
        new SecureRandom().nextBytes(challenges);
        in.readFully(challenges, 0, 32); // C || S
        check();
        byte[] token = pairedToken.getBytes(StandardCharsets.UTF_8);
        byte[] prk = null, key = null, plain = null;
        try {
            out.write(challenges, 32, 32);
            out.write(hmac(token, PROOF, challenges));
            out.flush();
            int size = in.readInt();
            if (size < 12 + 16 + 2 || size > 65536) throw failure();
            byte[] frame = new byte[size];
            in.readFully(frame);
            check();
            // RFC 5869 HKDF-SHA256, a single 32-byte output block.
            prk = hmac(challenges, token);
            key = hmac(prk, INFO, new byte[]{1});
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"),
                    new GCMParameterSpec(128, frame, 0, 12));
            cipher.updateAAD(INFO);
            cipher.updateAAD(challenges);
            plain = cipher.doFinal(frame, 12, size - 12);
            String text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(plain)).toString();
            JSONTokener parser = new JSONTokener(text);
            Object profiles = parser.nextValue();
            if (!(profiles instanceof JSONArray) || parser.nextClean() != 0 || parser.more()) throw failure();
            return (JSONArray) profiles;
        } finally {
            Arrays.fill(token, (byte)0);
            if (prk != null) Arrays.fill(prk, (byte)0);
            if (key != null) Arrays.fill(key, (byte)0);
            if (plain != null) Arrays.fill(plain, (byte)0);
        }
    }

    /** Final check after encryption, just before SQLite commits. */
    synchronized boolean canCommit() {
        if (!ready) return false;
        try { check(); return true; } catch (IOException expired) { return false; }
    }

    /** Call only after a successful commit. No failure acknowledgement discloses import state. */
    void acknowledge() throws IOException {
        try {
            LocalSocket socket;
            synchronized (this) {
                if (!ready) throw failure();
                check();
                ready = false;
                socket = peer;
            }
            OutputStream out = socket.getOutputStream();
            out.write(1);
            out.flush();
        } catch (Exception ignored) {
            throw failure();
        } finally {
            close();
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        ready = false;
        if (watchdog != null) watchdog.cancel();
        if (listener != null) {
            // shutdown also wakes a concurrent accept on kernels where closing the fd alone does not.
            try { Os.shutdown(listener.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (Exception ignored) {}
            try { listener.close(); } catch (Exception ignored) {}
        }
        if (peer != null) {
            try { Os.shutdown(peer.getFileDescriptor(), OsConstants.SHUT_RDWR); } catch (Exception ignored) {}
            try { peer.close(); } catch (Exception ignored) {}
        }
        peer = null;
        listener = null;
    }
}

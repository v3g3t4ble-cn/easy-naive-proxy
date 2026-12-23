package cn.easynaive.vpn;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

final class NaiveCore implements Closeable {
    private static final int PORT = 65500;
    static final String DNS = "10.66.0.2";
    static final int MTU = 1500;
    private final String token = UUID.randomUUID().toString();
    private final File tunnelConfig;
    private final File executable;
    private Process process;
    private final CountDownLatch probeClosed = new CountDownLatch(1);
    private volatile boolean listening;
    private volatile int problem;

    int problem() {
        return problem;
    }

    // Consume stderr privately. Retain only status codes, never the messages or destinations.
    private void monitor() {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.endsWith("] TEST_MARK_STARTUP")) {
                    listening = true;
                } else if (line.contains("Preamble error: ") || line.contains(" closed: ")) {
                    if (line.endsWith("ERR_PROXY_CERTIFICATE_INVALID") || line.contains(": ERR_CERT_")) {
                        problem = R.string.bad_certificate;
                    } else if (line.contains(": ERR_PROXY_AUTH_") ||
                            line.endsWith("ERR_INVALID_AUTH_CREDENTIALS")) {
                        problem = R.string.auth_error;
                    } else if (line.endsWith("ERR_PROXY_CONNECTION_FAILED") ||
                            line.endsWith("ERR_NAME_NOT_RESOLVED") || line.endsWith("ERR_QUIC_PROTOCOL_ERROR")) {
                        problem = R.string.unreachable;
                    } else if (line.endsWith(" closed: OK")) {
                        problem = 0;
                    }
                    if (line.contains("] Connection 0 closed: ")) probeClosed.countDown();
                }
            }
        } catch (IOException ignored) {
            // The child closes the pipe on exit.
        }
    }

    NaiveCore(Context context) {
        executable = new File(context.getApplicationInfo().nativeLibraryDir, "libnaive.so");
        tunnelConfig = new File(context.getCacheDir(), "tunnel.yml");
    }

    int start(String proxy) throws Exception {
        JSONObject config = new JSONObject()
                .put("listen", "socks://vpn:" + token + "@127.0.0.1:" + PORT)
                .put("proxy", proxy).put("log", "");
        // Keep node credentials out of process arguments and files.
        ProcessBuilder builder = new ProcessBuilder(executable.getPath(), "/proc/self/fd/0");
        builder.environment().put("TEST_MARK_STARTUP", "1");
        process = builder.redirectErrorStream(true).start();
        new Thread(this::monitor, "naive-status").start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(config.toString().getBytes(StandardCharsets.UTF_8));
        }
        long deadline = SystemClock.elapsedRealtime() + 12000;
        while (process.isAlive() && problem == 0 && SystemClock.elapsedRealtime() < deadline) {
            if (!listening) {
                Thread.sleep(30);
                continue;
            }
            try {
                // Naive can perform its TLS preamble before accepting the first SOCKS client.
                authenticate();
                // Process any preamble failure emitted before the local probe closed.
                probeClosed.await(250, TimeUnit.MILLISECONDS);
                if (process.isAlive()) return problem;
            } catch (SocketTimeoutException ignored) {
                Thread.sleep(50);
            }
        }
        if (problem != 0) return problem;
        return listening ? R.string.unreachable : R.string.core_error;
    }

    private void authenticate() throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PORT), 250);
            socket.setSoTimeout(800);
            OutputStream out = socket.getOutputStream();
            DataInputStream in = new DataInputStream(socket.getInputStream());
            out.write(new byte[]{5, 1, 2});
            if (in.readUnsignedShort() != 0x0502) throw new IOException();
            out.write(new byte[]{1, 3, 'v', 'p', 'n', (byte) token.length()});
            out.write(token.getBytes(StandardCharsets.US_ASCII));
            if (in.readUnsignedShort() != 0x0100) throw new IOException();
        }
    }

    String writeTunnelConfig() throws IOException {
        // Only the per-session loopback token is needed by the TUN adapter.
        String yaml = """
                tunnel:
                  mtu: %d
                socks5:
                  address: 127.0.0.1
                  port: %d
                  username: 'vpn'
                  password: '%s'
                mapdns:
                  address: %s
                  port: 53
                  network: 198.18.0.0
                  netmask: 255.254.0.0
                  cache-size: 8192
                misc:
                  log-file: null
                  log-level: error
                """;
        Files.write(tunnelConfig.toPath(), String.format(java.util.Locale.ROOT, yaml,
                MTU, PORT, token, DNS).getBytes(StandardCharsets.UTF_8));
        return tunnelConfig.getAbsolutePath();
    }

    boolean exited() throws InterruptedException {
        return process.waitFor(1, TimeUnit.SECONDS);
    }

    @Override public void close() {
        if (process != null) {
            process.destroyForcibly();
            // Keep port 65500 owned by this session until the child has exited.
            boolean interrupted = Thread.interrupted();
            try {
                process.waitFor(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
        tunnelConfig.delete();
    }
}

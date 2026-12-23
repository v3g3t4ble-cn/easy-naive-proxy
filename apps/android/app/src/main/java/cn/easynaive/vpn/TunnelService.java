package cn.easynaive.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.VpnService;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import hev.htproxy.TProxyService;

public final class TunnelService extends VpnService {
    private static final String STOP = "cn.easynaive.vpn.STOP";
    private static final String NODE = "node";
    private static final String CHANNEL = "vpn";
    private static final int NOTIFICATION = 1;
    // The native adapter is process-wide. The next start must wait for all prior cleanup.
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    // Activity and service share a process. Only the main thread reads or publishes UI state.
    static int status = R.string.idle;
    static long startedAt;
    static long nodeId;
    static Runnable listener;
    private Session session;

    static void connect(Context context, long node) {
        context.startForegroundService(new Intent(context, TunnelService.class).putExtra(NODE, node));
    }

    static void disconnect(Context context) {
        context.startService(new Intent(context, TunnelService.class).setAction(STOP));
    }

    private void publish(int state, long id) {
        status = state;
        nodeId = id;
        if (listener != null) listener.run();
    }

    private Notification notification(int state) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, TunnelService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_n)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(state))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, getString(R.string.disconnect), stop).build())
                .build();
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || STOP.equals(intent.getAction())) {
            stopSession(R.string.idle);
        } else if (session == null) {
            long id = intent.getLongExtra(NODE, 0);
            try {
                getSystemService(NotificationManager.class).createNotificationChannel(
                        new NotificationChannel(CHANNEL, getString(R.string.vpn_channel),
                                NotificationManager.IMPORTANCE_LOW));
                startForeground(NOTIFICATION, notification(R.string.connecting));
                session = new Session(id);
                publish(R.string.connecting, id);
                WORKER.execute(session);
            } catch (RuntimeException e) {
                session = null;
                publish(R.string.service_error, 0);
                stopSelf();
            }
        }
        return START_NOT_STICKY;
    }

    private void stopSession(int reason) {
        if (session == null) {
            stopSelf();
            return;
        }
        session.cancel(reason);
        publish(R.string.disconnecting, session.id);
    }

    @Override public void onRevoke() {
        MAIN.post(() -> stopSession(R.string.vpn_revoked));
    }

    @Override public void onDestroy() {
        if (session != null) {
            session.cancel(R.string.idle);
            session = null;
            publish(R.string.idle, 0);
        }
        super.onDestroy();
    }

    private ParcelFileDescriptor establishVpn() throws Exception {
        return new Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(NaiveCore.MTU)
                .addAddress("10.66.0.1", 32)
                .addAddress("fd66:6e61:6976::1", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer(NaiveCore.DNS)
                // Naive runs under our UID and needs the physical network for its upstream.
                .addDisallowedApplication(getPackageName())
                .setMetered(false)
                .establish();
    }

    private final class Session implements Runnable {
        final long id;
        volatile int stopReason;
        private volatile Thread thread;

        Session(long id) {
            this.id = id;
        }

        void cancel(int reason) {
            stopReason = reason;
            Thread running = thread;
            if (running != null) running.interrupt();
        }

        private void monitorTunnel(NaiveCore core) throws InterruptedException {
            int last = 0;
            do {
                int failure = core.problem();
                int state = failure == 0 ? R.string.connected : failure;
                if (last != state) {
                    MAIN.post(() -> {
                        if (session != this || stopReason != 0) return;
                        if (status == R.string.connecting) startedAt = SystemClock.elapsedRealtime();
                        publish(state, id);
                        getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(state));
                    });
                    last = state;
                }
            } while (stopReason == 0 && TProxyService.TProxyIsRunning() && !core.exited());
        }

        @Override public void run() {
            thread = Thread.currentThread();
            int error = R.string.node_error;
            try (NodeStore store = new NodeStore(TunnelService.this);
                 NaiveCore core = new NaiveCore(TunnelService.this)) {
                if (stopReason != 0) return;
                String proxy = store.proxy(id);
                error = R.string.core_error;
                int startupError = core.start(proxy);
                if (startupError != 0) {
                    error = startupError;
                    return;
                }
                if (stopReason != 0) return;

                error = R.string.service_error;
                String config = core.writeTunnelConfig();
                try (ParcelFileDescriptor tun = establishVpn()) {
                    if (tun == null || stopReason != 0) return;
                    if (!TProxyService.TProxyStartService(config, tun.getFd())) return;
                    try {
                        // JNI starts a worker that opens the config asynchronously.
                        Thread.sleep(150);
                        if (!TProxyService.TProxyIsRunning()) return;
                        error = R.string.tunnel_error;
                        monitorTunnel(core);
                    } finally {
                        TProxyService.TProxyStopService();
                    }
                }
            } catch (Exception | LinkageError ignored) {
                // Native, database and URL errors may contain private data.
            } finally {
                thread = null;
                int failure = error;
                MAIN.post(() -> {
                    if (session != this) return;
                    session = null;
                    stopForeground(STOP_FOREGROUND_REMOVE);
                    stopSelf();
                    publish(stopReason != 0 ? stopReason : failure, 0);
                });
            }
        }
    }
}

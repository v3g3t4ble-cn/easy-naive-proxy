package cn.easynaive.vpn;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.sqlite.SQLiteException;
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
    static TrafficMeter.Sample traffic;
    static Runnable trafficListener;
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
        if (id == 0 || state == R.string.connecting) traffic = null;
        if (listener != null) listener.run();
    }

    private Notification notification(int state) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, TunnelService.class).setAction(STOP), PendingIntent.FLAG_IMMUTABLE);
        boolean showRates = state == R.string.connected && traffic != null;
        String text = getString(state);
        if (showRates) {
            text = getString(R.string.notification_rates, TrafficMeter.format(traffic.downRate()),
                    TrafficMeter.format(traffic.upRate()));
        }
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_n)
                .setContentTitle(getString(showRates ? R.string.connected : R.string.app_name))
                .setContentText(text)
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

    private Builder vpnBuilder() {
        return new Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(NaiveCore.MTU)
                .addAddress("10.66.0.1", 32)
                .addAddress("fd66:6e61:6976::1", 128)
                .addRoute("0.0.0.0", 0)
                .addRoute("::", 0)
                .addDnsServer(NaiveCore.DNS)
                .setMetered(false);
    }

    private boolean applyScope(Builder builder) throws PackageManager.NameNotFoundException {
        return AppScope.load(this).configure(getPackageName(), name -> {
            if (!AppScope.eligible(getPackageManager().getApplicationInfo(name, 0))) return false;
            builder.addAllowedApplication(name);
            return true;
        }, name -> {
            builder.addDisallowedApplication(name);
            return true;
        });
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

        private void update(int state, TrafficMeter.Sample sample) {
            if (session != this || stopReason != 0) return;
            boolean notify = status != state || traffic == null || traffic.downRate() != sample.downRate()
                    || traffic.upRate() != sample.upRate();
            traffic = sample;
            if (status != state) {
                if (status == R.string.connecting) startedAt = SystemClock.elapsedRealtime();
                publish(state, id);
            } else if (trafficListener != null) {
                trafficListener.run();
            }
            if (notify) getSystemService(NotificationManager.class).notify(NOTIFICATION, notification(state));
        }

        private TrafficMeter.Sample saveTotals(NodeStore store, TrafficMeter.Sample sample, TrafficMeter.Sample saved) {
            if (sample.down() == 0 && sample.up() == 0) return saved;
            if (saved != null && sample.down() == saved.down() && sample.up() == saved.up()) return saved;
            try {
                store.saveTraffic(id, sample.totalDown(), sample.totalUp());
                return sample;
            } catch (SQLiteException ignored) {
                // A full disk must not interrupt the VPN. The next save uses absolute totals.
                return saved;
            }
        }

        private void monitorTunnel(NaiveCore core, NodeStore store, TrafficMeter meter)
                throws InterruptedException {
            int lastState = 0;
            long savedAt = SystemClock.elapsedRealtime();
            TrafficMeter.Sample last = null;
            TrafficMeter.Sample saved = null;
            try {
                do {
                    int failure = core.problem();
                    int state = failure == 0 ? R.string.connected : failure;
                    long now = SystemClock.elapsedRealtime();
                    TrafficMeter.Sample sample = meter.sample(TProxyService.TProxyGetStats(), now);
                    if (lastState != state || !sample.equals(last)) {
                        MAIN.post(() -> update(state, sample));
                        last = sample;
                        lastState = state;
                    }
                    if (now - savedAt >= 30_000) {
                        saved = saveTotals(store, sample, saved);
                        savedAt = now;
                    }
                } while (stopReason == 0 && TProxyService.TProxyIsRunning() && !core.exited());
            } finally {
                // Native teardown zeroes the counters, so sample before stopping the adapter.
                TrafficMeter.Sample end = meter.sample(TProxyService.TProxyGetStats(), SystemClock.elapsedRealtime());
                saveTotals(store, end, saved);
            }
        }

        @Override public void run() {
            thread = Thread.currentThread();
            int error = R.string.service_error;
            try (NodeStore store = new NodeStore(TunnelService.this);
                 NaiveCore core = new NaiveCore(TunnelService.this)) {
                if (stopReason != 0) return;
                Builder builder = vpnBuilder();
                if (!applyScope(builder)) {
                    error = R.string.apps_unavailable;
                    return;
                }
                error = R.string.node_error;
                String proxy = store.proxy(id);
                TrafficMeter meter = store.meter(id);
                error = R.string.core_error;
                int startupError = core.start(proxy);
                if (startupError != 0) {
                    error = startupError;
                    return;
                }
                if (stopReason != 0) return;

                error = R.string.service_error;
                String config = core.writeTunnelConfig();
                try (ParcelFileDescriptor tun = builder.establish()) {
                    if (tun == null || stopReason != 0) return;
                    if (!TProxyService.TProxyStartService(config, tun.getFd())) return;
                    try {
                        // JNI starts a worker that opens the config asynchronously.
                        Thread.sleep(150);
                        if (!TProxyService.TProxyIsRunning()) return;
                        error = R.string.tunnel_error;
                        monitorTunnel(core, store, meter);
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

package cn.easynaive.vpn;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.Button;
import android.widget.Chronometer;
import android.widget.EditText;
import android.widget.ImageButton;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.RadioButton;
import android.widget.TextView;
import android.widget.Toast;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public final class MainActivity extends Activity {
    private static final int VPN = 1, NOTIFICATIONS = 2;
    private static final String SELECTED = "selected";
    private static final ExecutorService IMPORTS = Executors.newSingleThreadExecutor();
    private final Runnable observer = this::reload;
    private final Runnable trafficObserver = this::renderTraffic;
    private NodeStore store;
    private List<NodeStore.Node> nodes;
    private long selected, pending;
    private ImageButton power;
    private Chronometer duration;
    private LinearLayout rows;
    private AlertDialog editor;
    private AppScopeDialog scopeDialog;

    @Override protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        setContentView(R.layout.main);
        View root = findViewById(R.id.root);
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            root.setOnApplyWindowInsetsListener((view, insets) -> {
                var bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
                return insets;
            });
        }
        int max = Math.round(560 * getResources().getDisplayMetrics().density);
        View content = findViewById(R.id.content);
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int pad = Math.max(0, (r - l - max) / 2) + Math.round(24 * getResources().getDisplayMetrics().density);
            content.setPadding(pad, 0, pad, content.getPaddingBottom());
        });
        if (saved != null) pending = saved.getLong("pending");
        store = new NodeStore(this);
        power = findViewById(R.id.power);
        duration = findViewById(R.id.duration);
        rows = findViewById(R.id.nodes);
        findViewById(R.id.scope).setOnClickListener(v -> {
            if (TunnelService.nodeId != 0 || pending != 0 || scopeDialog != null) return;
            scopeDialog = new AppScopeDialog(this, () -> {
                if (TunnelService.status == R.string.apps_unavailable) TunnelService.status = R.string.idle;
                render();
            });
            scopeDialog.setOnDismissListener(dialog -> scopeDialog = null);
            scopeDialog.show();
        });
        findViewById(R.id.add).setOnClickListener(v -> edit(null));
        power.setOnClickListener(v -> {
            if (TunnelService.nodeId != 0) TunnelService.disconnect(this);
            else if (nodes.isEmpty()) edit(null);
            else if (pending == 0) askPermission();
        });
    }

    @Override protected void onStart() {
        super.onStart();
        TunnelService.listener = observer;
        TunnelService.trafficListener = trafficObserver;
        reload();
    }

    @Override protected void onStop() {
        if (TunnelService.listener == observer) TunnelService.listener = null;
        if (TunnelService.trafficListener == trafficObserver) TunnelService.trafficListener = null;
        duration.stop();
        super.onStop();
    }

    @Override protected void onDestroy() {
        if (editor != null) editor.dismiss();
        if (scopeDialog != null) scopeDialog.dismiss();
        store.close();
        super.onDestroy();
    }

    @Override protected void onSaveInstanceState(Bundle state) {
        state.putLong("pending", pending);
        super.onSaveInstanceState(state);
    }

    private void askPermission() {
        pending = selected;
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED && !getPreferences(0).getBoolean("asked", false)) {
            getPreferences(0).edit().putBoolean("asked", true).apply();
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATIONS);
        } else {
            prepareVpn();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code == NOTIFICATIONS && pending != 0) prepareVpn();
    }

    private void prepareVpn() {
        try {
            Intent consent = VpnService.prepare(this);
            if (consent != null) startActivityForResult(consent, VPN);
            else startVpn();
        } catch (RuntimeException e) {
            pending = 0;
            toast(R.string.service_error);
        }
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != VPN) return;
        if (result == RESULT_OK) startVpn();
        else {
            pending = 0;
            toast(R.string.permission_denied);
        }
    }

    private void startVpn() {
        long id = pending;
        pending = 0;
        if (id == 0) return;
        try {
            TunnelService.connect(this, id);
        } catch (RuntimeException e) {
            toast(R.string.service_error);
        }
    }

    private void reload() {
        nodes = store.list();
        long saved = getPreferences(0).getLong(SELECTED, 0);
        selected = nodes.isEmpty() ? 0 : nodes.get(0).id;
        for (NodeStore.Node node : nodes) if (node.id == saved) selected = saved;
        render();
    }

    private void render() {
        int status = TunnelService.status;
        boolean empty = nodes.isEmpty();
        boolean active = TunnelService.nodeId != 0;
        boolean connected = status == R.string.connected;
        boolean stopping = status == R.string.disconnecting;
        AppScope routing = AppScope.load(this);
        TextView scope = findViewById(R.id.scope);
        if (status == R.string.apps_unavailable) scope.setText(R.string.scope);
        else if (routing.limited) scope.setText(getString(R.string.selected_count, routing.packages.size()));
        else scope.setText(R.string.all_apps);
        scope.setEnabled(!active);
        scope.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, active ? 0 : R.drawable.ic_expand, 0);
        int accent = getColor(connected ? R.color.active : R.color.ink);
        power.setImageResource(empty ? R.drawable.ic_add : R.drawable.ic_power);
        power.setContentDescription(getString(active ? R.string.disconnect :
                empty ? R.string.add_node : R.string.connect));
        power.setEnabled(!stopping);
        power.setAlpha(stopping || status == R.string.connecting ? 0.55f : 1f);
        power.setBackgroundTintList(ColorStateList.valueOf(accent));
        TextView label = findViewById(R.id.state);
        label.setText(empty ? R.string.add_node : status);
        boolean error = !empty && !connected && !stopping && status != R.string.idle && status != R.string.connecting;
        label.setTextColor(error ? getColor(R.color.negative) : accent);
        duration.setVisibility(connected ? View.VISIBLE : View.INVISIBLE);
        if (connected) {
            duration.setBase(TunnelService.startedAt);
            duration.start();
        } else duration.stop();
        renderTraffic();
        findViewById(R.id.spacer).setVisibility(empty ? View.INVISIBLE : View.GONE);
        findViewById(R.id.nodeHeader).setVisibility(empty ? View.GONE : View.VISIBLE);
        findViewById(R.id.add).setVisibility(active ? View.INVISIBLE : View.VISIBLE);
        rows.removeAllViews();
        for (NodeStore.Node node : nodes) {
            View row = getLayoutInflater().inflate(R.layout.node, rows, false);
            ((TextView) row.findViewById(R.id.name)).setText(node.name);
            ((TextView) row.findViewById(R.id.endpoint)).setText(
                    getString(R.string.address, node.quic ? "QUIC" : "HTTPS", node.endpoint));
            RadioButton radio = row.findViewById(R.id.check);
            boolean checked = node.id == (active ? TunnelService.nodeId : selected);
            radio.setChecked(checked);
            radio.setButtonTintList(ColorStateList.valueOf(checked ? accent : getColor(R.color.muted)));
            if (!active) row.setOnClickListener(v -> {
                selected = node.id;
                getPreferences(0).edit().putLong(SELECTED, node.id).apply();
                render();
            });
            View more = row.findViewById(R.id.more);
            more.setVisibility(active ? View.INVISIBLE : View.VISIBLE);
            more.setOnClickListener(v -> menu(v, node));
            rows.addView(row);
        }
    }

    private void renderTraffic() {
        TrafficMeter.Sample sample = TunnelService.traffic;
        boolean live = sample != null;
        long totalDown = 0;
        long totalUp = 0;
        if (live) {
            totalDown = sample.totalDown();
            totalUp = sample.totalUp();
            setValue(R.id.downRate, getString(R.string.rate, TrafficMeter.format(sample.downRate())));
            setValue(R.id.upRate, getString(R.string.rate, TrafficMeter.format(sample.upRate())));
            setValue(R.id.down, TrafficMeter.format(sample.down()));
            setValue(R.id.up, TrafficMeter.format(sample.up()));
        } else {
            for (NodeStore.Node node : nodes) {
                if (node.id != selected) continue;
                totalDown = node.totalDown;
                totalUp = node.totalUp;
                break;
            }
        }
        boolean visible = live || totalDown > 0 || totalUp > 0;
        findViewById(R.id.traffic).setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        findViewById(R.id.rates).setVisibility(live ? View.VISIBLE : View.GONE);
        findViewById(R.id.session).setVisibility(live ? View.VISIBLE : View.GONE);
        setValue(R.id.totalDown, TrafficMeter.format(totalDown));
        setValue(R.id.totalUp, TrafficMeter.format(totalUp));
    }

    private void setValue(int id, String value) {
        TextView text = findViewById(id);
        if (!value.contentEquals(text.getText())) text.setText(value);
    }

    private void menu(View view, NodeStore.Node node) {
        PopupMenu menu = new PopupMenu(this, view);
        menu.getMenu().add(R.string.edit_node).setOnMenuItemClickListener(item -> {
            edit(node);
            return true;
        });
        if (node.totalDown > 0 || node.totalUp > 0) {
            menu.getMenu().add(R.string.reset_traffic).setOnMenuItemClickListener(item -> {
                new AlertDialog.Builder(this).setMessage(getString(R.string.reset_prompt, node.name))
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.reset_traffic, (d, which) -> {
                            store.saveTraffic(node.id, 0, 0);
                            reload();
                        }).show();
                return true;
            });
        }
        menu.getMenu().add(R.string.delete_node).setOnMenuItemClickListener(item -> {
            new AlertDialog.Builder(this).setMessage(getString(R.string.delete_prompt, node.name))
                    .setNegativeButton(R.string.cancel, null)
                    .setPositiveButton(R.string.delete, (d, which) -> {
                        store.delete(node.id);
                        reload();
                    }).show();
            return true;
        });
        menu.show();
    }

    private void edit(NodeStore.Node node) {
        View form = getLayoutInflater().inflate(R.layout.editor, null);
        EditText name = form.findViewById(R.id.name);
        EditText url = form.findViewById(R.id.secret);
        if (node != null) {
            name.setText(node.name);
            name.setSelection(node.name.length());
            url.setHint(node.endpoint);
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(node == null ? R.string.add_node : R.string.edit_node)
                .setView(form).setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.save, null).create();
        editor = dialog;
        AtomicBoolean dismissed = new AtomicBoolean();
        dialog.setOnDismissListener(d -> {
            dismissed.set(true);
            url.setText("");
            if (editor == dialog) editor = null;
        });
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        dialog.show();
        name.requestFocus();
        Button save = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        url.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_DONE) return false;
            if (save.isEnabled()) save.performClick();
            return true;
        });
        save.setOnClickListener(v -> {
            if (!save.isEnabled()) return;
            String title = name.getText().toString().trim();
            String source = url.getText().toString().trim();
            if (title.isEmpty() || title.codePointCount(0, title.length()) > 100
                    || title.matches(".*\\p{Cc}.*")) {
                name.setError(getString(R.string.invalid_name));
                return;
            }
            if (source.isEmpty()) {
                if (node == null) url.setError(getString(R.string.invalid_url));
                else {
                    store.rename(node.id, title);
                    dialog.dismiss();
                    reload();
                }
                return;
            }
            save.setEnabled(false);
            name.setEnabled(false);
            url.setEnabled(false);
            save.setText(R.string.saving);
            IMPORTS.execute(() -> {
                int error = 0;
                try {
                    List<NodeImport.Entry> imported = NodeImport.load(title, source);
                    if (dismissed.get()) return;
                    if (node != null && imported.size() != 1) {
                        error = R.string.single_only;
                    } else {
                        try (NodeStore db = new NodeStore(getApplicationContext())) {
                            long id = db.save(imported, node == null ? 0 : node.id);
                            if (node == null) getPreferences(0).edit().putLong(SELECTED, id).apply();
                        }
                    }
                } catch (IOException e) {
                    error = R.string.import_error;
                } catch (IllegalArgumentException e) {
                    error = R.string.invalid_url;
                } catch (Exception e) {
                    error = R.string.save_error;
                }
                int result = error;
                runOnUiThread(() -> {
                    if (isDestroyed() || isFinishing()) return;
                    if (result == 0) {
                        dialog.dismiss();
                        reload();
                    } else if (dialog.isShowing()) {
                        save.setEnabled(true);
                        name.setEnabled(true);
                        url.setEnabled(true);
                        save.setText(R.string.save);
                        url.setError(getString(result));
                    }
                });
            });
        });
    }

    private void toast(int message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }
}

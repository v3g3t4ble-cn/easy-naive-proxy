package cn.easynaive.vpn;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.Switch;
import android.widget.TextView;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

final class AppScopeDialog extends AlertDialog {
    private final Activity activity;
    private final Switch limited;
    private final EditText search;
    private final View results;
    private final TextView empty;
    private final ListView list;
    private final Set<String> selected;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AppsAdapter adapter = new AppsAdapter();
    private boolean loading;
    private List<App> installed;

    AppScopeDialog(Activity activity, Runnable onSaved) {
        super(activity);
        this.activity = activity;
        AppScope current = AppScope.load(activity);
        selected = new HashSet<>(current.packages);
        View form = activity.getLayoutInflater().inflate(R.layout.app_scope,
                activity.findViewById(android.R.id.content), false);
        limited = form.findViewById(R.id.limited);
        limited.setChecked(current.limited);
        search = form.findViewById(R.id.search);
        results = form.findViewById(R.id.results);
        empty = form.findViewById(R.id.empty);
        list = form.findViewById(R.id.apps);
        list.setAdapter(adapter);
        list.setEmptyView(empty);
        list.setOnItemClickListener((parent, view, position, id) -> {
            String name = adapter.getItem(position).info.packageName;
            if (!selected.add(name)) selected.remove(name);
            adapter.notifyDataSetChanged();
            updateSave();
        });
        limited.setOnCheckedChangeListener((button, checked) -> updateMode());
        search.addTextChangedListener(new TextWatcher() {
            @Override public void afterTextChanged(Editable text) { filter(); }
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
        });

        setTitle(R.string.scope);
        setView(form);
        setButton(BUTTON_NEGATIVE, activity.getString(R.string.cancel), (OnClickListener) null);
        setButton(BUTTON_POSITIVE, activity.getString(R.string.save), (dialog, which) -> {
            if (TunnelService.nodeId != 0 || (limited.isChecked() && selected.isEmpty())) return;
            new AppScope(limited.isChecked(), selected).save(activity);
            onSaved.run();
        });
        getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN
                | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        setOnShowListener(dialog -> updateMode());
    }

    @Override public void dismiss() {
        worker.shutdownNow();
        super.dismiss();
    }

    private void updateMode() {
        int visibility = limited.isChecked() ? View.VISIBLE : View.GONE;
        search.setVisibility(visibility);
        results.setVisibility(visibility);
        if (limited.isChecked() && !loading && installed == null) {
            loading = true;
            Set<String> previous = new HashSet<>(selected);
            worker.execute(() -> loadApps(previous));
        }
        updateSave();
    }

    private void updateSave() {
        Button save = getButton(BUTTON_POSITIVE);
        save.setEnabled(!limited.isChecked() || (installed != null && !selected.isEmpty()));
        save.setText(limited.isChecked() ? activity.getString(R.string.save_count, selected.size())
                : activity.getString(R.string.save));
    }

    private void loadApps(Set<String> previous) {
        PackageManager pm = activity.getPackageManager();
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Set<String> seen = new HashSet<>();
        List<App> apps = new ArrayList<>();
        for (ResolveInfo result : pm.queryIntentActivities(launcher, 0)) {
            if (Thread.currentThread().isInterrupted()) return;
            ApplicationInfo info = result.activityInfo.applicationInfo;
            if (AppScope.eligible(info) && seen.add(info.packageName)) {
                apps.add(new App(info, info.loadLabel(pm).toString()));
            }
        }
        Collator order = Collator.getInstance();
        apps.sort(Comparator.comparing((App app) -> !previous.contains(app.info.packageName))
                .thenComparing(app -> app.label, order)
                .thenComparing(app -> app.info.packageName));
        activity.runOnUiThread(() -> {
            if (!isShowing()) return;
            installed = apps;
            selected.retainAll(seen);
            empty.setText(R.string.apps_empty);
            filter();
            updateSave();
        });
    }

    private void filter() {
        if (installed == null) return;
        String query = search.getText().toString().trim().toLowerCase(Locale.ROOT);
        adapter.visible.clear();
        for (App app : installed) {
            if (app.label.toLowerCase(Locale.ROOT).contains(query)
                    || app.info.packageName.toLowerCase(Locale.ROOT).contains(query)) {
                adapter.visible.add(app);
            }
        }
        adapter.notifyDataSetChanged();
        list.setSelection(0);
    }

    private static final class App {
        final ApplicationInfo info;
        final String label;
        Drawable icon;
        boolean requested;

        App(ApplicationInfo info, String label) {
            this.info = info;
            this.label = label;
        }
    }

    private final class AppsAdapter extends BaseAdapter {
        final List<App> visible = new ArrayList<>();

        @Override public int getCount() { return visible.size(); }
        @Override public App getItem(int position) { return visible.get(position); }
        @Override public long getItemId(int position) { return position; }

        @Override public View getView(int position, View row, ViewGroup parent) {
            if (row == null) row = activity.getLayoutInflater().inflate(R.layout.app_choice, parent, false);
            App app = getItem(position);
            ((TextView) row.findViewById(R.id.label)).setText(app.label);
            ((TextView) row.findViewById(R.id.packageName)).setText(app.info.packageName);
            ((CheckBox) row.findViewById(R.id.selected)).setChecked(selected.contains(app.info.packageName));
            ImageView icon = row.findViewById(R.id.icon);
            icon.setTag(app);
            icon.setImageDrawable(app.icon);
            if (!app.requested && !worker.isShutdown()) {
                app.requested = true;
                worker.execute(() -> {
                    Drawable image = app.info.loadIcon(activity.getPackageManager());
                    activity.runOnUiThread(() -> {
                        if (!isShowing()) return;
                        app.icon = image;
                        ImageView target = list.findViewWithTag(app);
                        if (target != null) target.setImageDrawable(image);
                    });
                });
            }
            return row;
        }
    }
}

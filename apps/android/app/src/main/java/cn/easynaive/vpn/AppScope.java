package cn.easynaive.vpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;

import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

final class AppScope {
    private static final String PREFERENCES = "vpn_scope";
    private static final String LIMITED = "limited";
    private static final String PACKAGES = "packages";

    final boolean limited;
    final Set<String> packages;

    AppScope(boolean limited, Set<String> packages) {
        this.limited = limited;
        this.packages = Collections.unmodifiableSet(new HashSet<>(packages));
    }

    static AppScope load(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
        return new AppScope(prefs.getBoolean(LIMITED, false),
                prefs.getStringSet(PACKAGES, Collections.emptySet()));
    }

    void save(Context context) {
        if (limited && packages.isEmpty()) throw new IllegalArgumentException();
        context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE).edit()
                .putBoolean(LIMITED, limited).putStringSet(PACKAGES, packages).apply();
    }

    static boolean eligible(ApplicationInfo app) {
        // Naive runs under this UID and needs the physical network to reach its upstream.
        return app.enabled && app.uid != android.os.Process.myUid();
    }

    interface PackageRule {
        boolean add(String name) throws PackageManager.NameNotFoundException;
    }

    boolean configure(String self, PackageRule allow, PackageRule exclude)
            throws PackageManager.NameNotFoundException {
        if (!limited) {
            return exclude.add(self);
        }
        // Android forbids mixing allowed and disallowed applications on a single builder.
        boolean applied = false;
        for (String name : packages) {
            if (name.equals(self)) continue;
            try {
                if (allow.add(name)) applied = true;
            } catch (PackageManager.NameNotFoundException ignored) {
                // An app can be uninstalled after the user saved their selection.
            }
        }
        // Establishing with zero allowed packages would silently route ALL applications.
        return applied;
    }
}

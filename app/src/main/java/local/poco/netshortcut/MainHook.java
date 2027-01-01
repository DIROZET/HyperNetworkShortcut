package local.poco.netshortcut;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.view.View;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;
import java.util.Set;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final long MASK_NR_ONLY = 1L << 19;
    private static final long MASK_LTE_ONLY = (1L << 12) | (1L << 18);
    private static final long MASK_3G_ONLY =
            (1L << 2) | (1L << 7) | (1L << 8) | (1L << 9) | (1L << 14);
    private static final int REASON_USER = 0;

    private final Set<String> hookedNetworkClasses = new HashSet<>();

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        String pkg = lpparam.packageName;
        if ("com.android.systemui".equals(pkg) || "miui.systemui.plugin".equals(pkg)) {
            hookCellularTileLongClick(lpparam.classLoader);
        }
        if ("com.android.phone".equals(pkg) || "com.android.settings".equals(pkg)) {
            hookPreferredNetworkScreens(lpparam.classLoader);
        }
    }

    private void hookCellularTileLongClick(ClassLoader cl) {
        String[] tileCandidates = {
                "com.android.systemui.qs.tiles.CellularTile",
                "com.android.systemui.qs.tiles.MiuiCellularTile",
                "miui.systemui.controlcenter.qs.tile.CellularTile"
        };
        for (String clsName : tileCandidates) {
            Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
            if (cls == null) continue;
            for (Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals("handleLongClick") && !m.getName().equals("handleSecondaryClick")) {
                    continue;
                }
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Context ctx = findContext(param.thisObject, param.args);
                        if (ctx == null) return;
                        collapseControlCenter(param.thisObject, ctx);
                        new Handler(Looper.getMainLooper()).postDelayed(
                                () -> openPreferredNetworkForDefaultSim(ctx),
                                80L
                        );
                        param.setResult(null);
                    }
                });
            }
        }
    }

    private void collapseControlCenter(Object tileObj, Context ctx) {
        // 1) QSTileHost / MiuiQSTileHost collapsePanels()
        for (String field : new String[]{"mHost", "host"}) {
            try {
                Object host = XposedHelpers.getObjectField(tileObj, field);
                if (host != null) {
                    XposedHelpers.callMethod(host, "collapsePanels");
                }
            } catch (Throwable ignored) {}
        }

        // 2) StatusBarManager.collapsePanels()
        try {
            Object sbm = ctx.getSystemService("statusbar");
            if (sbm != null) {
                XposedHelpers.callMethod(sbm, "collapsePanels");
            }
        } catch (Throwable ignored) {}

        // 3) Legacy / HyperOS fallback broadcast
        try {
            ctx.sendBroadcast(new Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS));
        } catch (Throwable ignored) {}
    }

    private Context findContext(Object target, Object[] args) {
        if (args != null) {
            for (Object a : args) {
                if (a instanceof View) return ((View) a).getContext();
                if (a instanceof Context) return (Context) a;
            }
        }
        for (String field : new String[]{"mContext", "context"}) {
            try {
                Object v = XposedHelpers.getObjectField(target, field);
                if (v instanceof Context) return (Context) v;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void openPreferredNetworkForDefaultSim(Context ctx) {
        int subId = SubscriptionManager.getDefaultDataSubscriptionId();
        if (!SubscriptionManager.isValidSubscriptionId(subId)) {
            subId = SubscriptionManager.getDefaultSubscriptionId();
        }

        Intent miuiIntent = new Intent();
        miuiIntent.setComponent(new ComponentName(
                "com.android.phone",
                "com.android.phone.settings.PreferredNetworkTypeListPreference"
        ));
        miuiIntent.putExtra("android.provider.extra.SUB_ID", subId);
        miuiIntent.putExtra("subscription", subId);
        miuiIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            ctx.startActivity(miuiIntent);
            return;
        } catch (Throwable ignored) {}

        Intent fallback = new Intent("android.settings.NETWORK_OPERATOR_SETTINGS");
        fallback.putExtra("android.provider.extra.SUB_ID", subId);
        fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            ctx.startActivity(fallback);
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut launch error: " + t);
        }
    }

    private void hookPreferredNetworkScreens(ClassLoader cl) {
        String[] fragCandidates = {
                "com.android.phone.settings.PreferredNetworkTypeListPreference",
                "com.android.phone.settings.PreferredNetworkTypeListFragment",
                "com.android.phone.settings.PreferredNetworkTypeActivity",
                "com.android.phone.settings.MiuiPreferredNetworkTypeListPreference",
                "com.android.phone.settings.MiuiPreferredNetworkTypeListFragment",
                "com.android.settings.network.telephony.PreferredNetworkModePreferenceController"
        };
        for (String clsName : fragCandidates) {
            hookTargetClass(XposedHelpers.findClassIfExists(clsName, cl), cl);
        }

        // Catch dynamically loaded PreferredNetwork* classes on HyperOS 3
        XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object res = param.getResult();
                if (!(res instanceof Class<?>)) return;
                Class<?> c = (Class<?>) res;
                String name = c.getName();
                if (name.contains("PreferredNetwork") && !name.contains("$")) {
                    hookTargetClass(c, c.getClassLoader());
                }
            }
        });
    }

    private void hookTargetClass(Class<?> cls, ClassLoader cl) {
        if (cls == null) return;
        synchronized (hookedNetworkClasses) {
            if (!hookedNetworkClasses.add(cls.getName())) return;
        }
        XposedBridge.log("HyperNetworkShortcut hooked screen: " + cls.getName());

        String[] lifecycleMethods = {"onCreate", "onCreatePreferences", "onViewCreated", "onResume"};
        for (String methodName : lifecycleMethods) {
            XposedBridge.hookAllMethods(cls, methodName, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    injectStrictNetworkOptions(param.thisObject, cl);
                    new Handler(Looper.getMainLooper()).postDelayed(
                            () -> injectStrictNetworkOptions(param.thisObject, cl),
                            150L
                    );
                }
            });
        }
    }

    private void injectStrictNetworkOptions(Object target, ClassLoader cl) {
        try {
            Object screen = XposedHelpers.callMethod(target, "getPreferenceScreen");
            if (screen == null) return;
            if (XposedHelpers.callMethod(screen, "findPreference", "only_5g_nr") != null) return;

            Context ctx = (Context) XposedHelpers.callMethod(screen, "getContext");
            int subId = extractSubId(target);

            Object container = findTargetContainer(screen);
            Class<?> radioPrefCls = findPreferenceClass(cl, container);
            if (radioPrefCls == null) return;

            addOption(ctx, container, radioPrefCls, "only_5g_nr", "Только 5G", subId, MASK_NR_ONLY, 100);
            addOption(ctx, container, radioPrefCls, "only_4g_lte", "Только 4G", subId, MASK_LTE_ONLY, 101);
            addOption(ctx, container, radioPrefCls, "only_3g_umts", "Только 3G", subId, MASK_3G_ONLY, 102);
            XposedBridge.log("HyperNetworkShortcut added 5G/4G/3G options into " + container.getClass().getName());
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut inject error: " + t);
        }
    }

    private Object findTargetContainer(Object screen) {
        try {
            int count = (int) XposedHelpers.callMethod(screen, "getPreferenceCount");
            for (int i = 0; i < count; i++) {
                Object child = XposedHelpers.callMethod(screen, "getPreference", i);
                if (child != null && child.getClass().getName().contains("Category")) {
                    return child;
                }
            }
        } catch (Throwable ignored) {}
        return screen;
    }

        private Class<?> findPreferenceClass(ClassLoader cl, Object container) {
        try {
            int count = (int) XposedHelpers.callMethod(container, "getPreferenceCount");
            if (count > 0) {
                Object existing = XposedHelpers.callMethod(container, "getPreference", 0);
                if (existing != null) {
                    return existing.getClass();
                }
            }
        } catch (Throwable ignored) {}

        String[] candidates = {
                "miuix.preference.RadioButtonPreference",
                "miuix.preference.SingleChoicePreference",
                "androidx.preference.Preference",
                "android.preference.Preference"
        };
        for (String name : candidates) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls != null) return cls;
        }
        return null;
    }

    private int extractSubId(Object target) {
        for (String field : new String[]{"mSubId", "subId"}) {
            try {
                return XposedHelpers.getIntField(target, field);
            } catch (Throwable ignored) {}
        }
        try {
            Bundle args = (Bundle) XposedHelpers.callMethod(target, "getArguments");
            if (args != null) {
                int s = args.getInt("android.provider.extra.SUB_ID",
                        args.getInt("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID));
                if (SubscriptionManager.isValidSubscriptionId(s)) return s;
            }
        } catch (Throwable ignored) {}
        return SubscriptionManager.getDefaultDataSubscriptionId();
    }

    private void addOption(
            Context ctx,
            Object container,
            Class<?> prefCls,
            String key,
            String title,
            int subId,
            long bitmask,
            int order
    ) throws Throwable {
        Object pref;
        try {
            pref = XposedHelpers.newInstance(prefCls, ctx);
        } catch (Throwable ignored) {
            pref = XposedHelpers.newInstance(prefCls, ctx, null);
        }
        XposedHelpers.callMethod(pref, "setKey", key);
        XposedHelpers.callMethod(pref, "setTitle", title);
        try {
            XposedHelpers.callMethod(pref, "setOrder", order);
        } catch (Throwable ignored) {}

        Class<?> listenerCls = null;
        for (Method m : pref.getClass().getMethods()) {
            if (m.getName().equals("setOnPreferenceClickListener") && m.getParameterCount() == 1) {
                listenerCls = m.getParameterTypes()[0];
                break;
            }
        }
        if (listenerCls != null) {
            Object proxy = Proxy.newProxyInstance(
                    listenerCls.getClassLoader(),
                    new Class<?>[]{listenerCls},
                    (p, method, args) -> {
                        if ("onPreferenceClick".equals(method.getName())) {
                            applyBitmask(ctx, subId, bitmask);
                            return true;
                        }
                        return false;
                    }
            );
            XposedHelpers.callMethod(pref, "setOnPreferenceClickListener", proxy);
        }
        XposedHelpers.callMethod(container, "addPreference", pref);
    }

    private void applyBitmask(Context ctx, int subId, long bitmask) {
        TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
        if (tm == null) return;
        TelephonyManager subTm = SubscriptionManager.isValidSubscriptionId(subId)
                ? tm.createForSubscriptionId(subId)
                : tm;
        try {
            XposedHelpers.callMethod(subTm, "setAllowedNetworkTypesForReason", REASON_USER, bitmask);
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut setAllowedNetworkTypes error: " + t);
        }
    }
}

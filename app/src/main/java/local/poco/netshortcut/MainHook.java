package local.poco.netshortcut;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.view.View;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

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

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        String pkg = lpparam.packageName;
        if ("com.android.systemui".equals(pkg) || "miui.systemui.plugin".equals(pkg)) {
            hookCellularTileLongClick(lpparam.classLoader);
        }
        if ("com.android.phone".equals(pkg) || "com.android.settings".equals(pkg)) {
            hookPreferredNetworkFragment(lpparam.classLoader);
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
                        openPreferredNetworkForDefaultSim(ctx);
                        param.setResult(null);
                    }
                });
            }
        }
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

    private void hookPreferredNetworkFragment(ClassLoader cl) {
        String[] fragCandidates = {
                "com.android.phone.settings.PreferredNetworkTypeListPreference",
                "com.android.phone.settings.PreferredNetworkTypeListFragment"
        };
        for (String clsName : fragCandidates) {
            Class<?> cls = XposedHelpers.findClassIfExists(clsName, cl);
            if (cls == null) continue;
            XposedBridge.hookAllMethods(cls, "onCreate", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    injectStrictNetworkOptions(param.thisObject, cl);
                }
            });
            XposedBridge.hookAllMethods(cls, "onCreatePreferences", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    injectStrictNetworkOptions(param.thisObject, cl);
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

            Class<?> radioPrefCls = XposedHelpers.findClassIfExists(
                    "miuix.preference.RadioButtonPreference", cl);
            if (radioPrefCls == null) {
                radioPrefCls = XposedHelpers.findClassIfExists(
                        "androidx.preference.Preference", cl);
            }
            if (radioPrefCls == null) {
                radioPrefCls = XposedHelpers.findClassIfExists(
                        "android.preference.Preference", cl);
            }
            if (radioPrefCls == null) return;

            addOption(ctx, screen, radioPrefCls, "only_5g_nr", "Только 5G", subId, MASK_NR_ONLY);
            addOption(ctx, screen, radioPrefCls, "only_4g_lte", "Только 4G", subId, MASK_LTE_ONLY);
            addOption(ctx, screen, radioPrefCls, "only_3g_umts", "Только 3G", subId, MASK_3G_ONLY);
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut inject error: " + t);
        }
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
            Object screen,
            Class<?> prefCls,
            String key,
            String title,
            int subId,
            long bitmask
    ) throws Throwable {
        Object pref = XposedHelpers.newInstance(prefCls, ctx);
        XposedHelpers.callMethod(pref, "setKey", key);
        XposedHelpers.callMethod(pref, "setTitle", title);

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
        XposedHelpers.callMethod(screen, "addPreference", pref);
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

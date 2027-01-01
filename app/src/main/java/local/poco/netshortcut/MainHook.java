package local.poco.netshortcut;

import android.app.Activity;
import android.app.Dialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Executor;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    private static final long MASK_NR_ONLY = 1L << 19;
    private static final long MASK_LTE_ONLY = (1L << 12) | (1L << 18);
    private static final long MASK_3G_ONLY = (1L << 2) | (1L << 7) | (1L << 8) | (1L << 9) | (1L << 14);
    private static final int REASON_USER = 0;

    private static final int TETHERING_USB = 1;
    private static final long USB_FUNCTION_RNDIS = 1L << 5;
    private static final String USB_ROW_TAG = "poco_usb_tether_row";

    private final Set<String> hookedClasses = new HashSet<>();
    private volatile Activity activeUsbActivity;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        String pkg = lpparam.packageName;
        if ("com.android.systemui".equals(pkg) || "miui.systemui.plugin".equals(pkg)) {
            hookCellularTile(lpparam.classLoader);
        }
        if ("com.android.phone".equals(pkg) || "com.android.settings".equals(pkg)) {
            hookTargetClass(XposedHelpers.findClassIfExists(
                    "com.android.phone.settings.PreferredNetworkTypeListPreference",
                    lpparam.classLoader), lpparam.classLoader);
            hookTargetClass(XposedHelpers.findClassIfExists(
                    "com.android.phone.settings.PreferredNetworkTypeListFragment",
                    lpparam.classLoader), lpparam.classLoader);
        }
        if ("com.android.settings".equals(pkg)) {
            hookUsbDetailsMenu(lpparam.classLoader);
        }
    }

    private void hookCellularTile(ClassLoader cl) {
        String[] tiles = {
                "com.android.systemui.qs.tiles.CellularTile",
                "com.android.systemui.qs.tiles.MiuiCellularTile",
                "miui.systemui.controlcenter.qs.tile.CellularTile"
        };
        for (String name : tiles) {
            Class<?> cls = XposedHelpers.findClassIfExists(name, cl);
            if (cls == null) continue;
            for (Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals("handleLongClick") && !m.getName().equals("handleSecondaryClick")) continue;
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        Context ctx = findContext(param.thisObject, param.args);
                        if (ctx == null) return;
                        collapsePanels(param.thisObject, ctx);
                        new Handler(Looper.getMainLooper()).postDelayed(() -> openNetworkScreen(ctx), 80L);
                        param.setResult(null);
                    }
                });
            }
        }
    }

    private void collapsePanels(Object tile, Context ctx) {
        for (String f : new String[]{"mHost", "host"}) {
            try {
                Object h = XposedHelpers.getObjectField(tile, f);
                if (h != null) XposedHelpers.callMethod(h, "collapsePanels");
            } catch (Throwable ignored) {}
        }
        try {
            Object sbm = ctx.getSystemService("statusbar");
            if (sbm != null) XposedHelpers.callMethod(sbm, "collapsePanels");
        } catch (Throwable ignored) {}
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
        for (String f : new String[]{"mContext", "context"}) {
            try {
                Object v = XposedHelpers.getObjectField(target, f);
                if (v instanceof Context) return (Context) v;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private void openNetworkScreen(Context ctx) {
        int subId = SubscriptionManager.getDefaultDataSubscriptionId();
        if (!SubscriptionManager.isValidSubscriptionId(subId)) {
            subId = SubscriptionManager.getDefaultSubscriptionId();
        }
        Intent i = new Intent();
        i.setComponent(new ComponentName(
                "com.android.phone",
                "com.android.phone.settings.PreferredNetworkTypeListPreference"));
        i.putExtra("android.provider.extra.SUB_ID", subId);
        i.putExtra("subscription", subId);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            ctx.startActivity(i);
            return;
        } catch (Throwable ignored) {}
        Intent fb = new Intent("android.settings.NETWORK_OPERATOR_SETTINGS");
        fb.putExtra("android.provider.extra.SUB_ID", subId);
        fb.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        try {
            ctx.startActivity(fb);
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut launch error: " + t);
        }
    }

    private void hookUsbDetailsMenu(ClassLoader cl) {
        Handler main = new Handler(Looper.getMainLooper());
        XposedBridge.hookAllMethods(Activity.class, "onResume", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!(param.thisObject instanceof Activity)) return;
                Activity act = (Activity) param.thisObject;
                String clsName = act.getClass().getName();
                if (!clsName.toLowerCase().contains("usb")) return;
                XposedBridge.log("HyperNetworkShortcut USB activity resumed: " + clsName);
                activeUsbActivity = act;
                main.postDelayed(() -> injectUsbOptionIntoActivity(act, cl), 100L);
                main.postDelayed(() -> injectUsbOptionIntoActivity(act, cl), 350L);
            }
        });

        XposedBridge.hookAllMethods(Activity.class, "onDestroy", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (activeUsbActivity == param.thisObject) activeUsbActivity = null;
            }
        });

        XposedBridge.hookAllMethods(Dialog.class, "show", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Dialog dlg = (Dialog) param.thisObject;
                XposedBridge.log("HyperNetworkShortcut Dialog.show: " + dlg.getClass().getName());
                main.postDelayed(() -> {
                    Window w = dlg.getWindow();
                    if (w != null && w.getDecorView() != null) {
                        injectUsbRowIntoViewTree(dlg.getContext(), w.getDecorView(), dlg, activeUsbActivity);
                    }
                }, 100L);
            }
        });
    }

    private void injectUsbOptionIntoActivity(Activity act, ClassLoader cl) {
        if (act == null || act.isFinishing()) return;
        Window w = act.getWindow();
        if (w == null || w.getDecorView() == null) return;
        View root = w.getDecorView();
        if (root.findViewWithTag(USB_ROW_TAG) != null) return;

        ViewGroup rv = findUsbListContainer(root);
        if (rv == null) return;

        rv.setPadding(rv.getPaddingLeft(), rv.getPaddingTop(), rv.getPaddingRight(), 0);
        try {
            XposedHelpers.callMethod(rv, "setClipToPadding", false);
        } catch (Throwable ignored) {}

        boolean active = isUsbTetheringActive();
        if (active) {
            clearNativeUsbSelection(rv);
        }

        LinearLayout row = buildUsbRow(act, rv, active);
        row.setTag(USB_ROW_TAG);
        row.setOnClickListener(v -> {
            clearNativeUsbSelection(rv);
            enableUsbTethering(act, null, act);
        });

        View child = rv;
        ViewGroup cur = rv.getParent() instanceof ViewGroup ? (ViewGroup) rv.getParent() : null;
        while (cur != null) {
            if (cur instanceof LinearLayout
                    && ((LinearLayout) cur).getOrientation() == LinearLayout.VERTICAL) {
                int idx = cur.indexOfChild(child) + 1;
                cur.addView(row, idx);
                return;
            }
            child = cur;
            cur = cur.getParent() instanceof ViewGroup ? (ViewGroup) cur.getParent() : null;
        }

        View content = act.findViewById(android.R.id.content);
        if (content instanceof ViewGroup) {
            float d = act.getResources().getDisplayMetrics().density;
            LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) row.getLayoutParams();
            android.widget.FrameLayout.LayoutParams flp = new android.widget.FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    lp.height,
                    Gravity.BOTTOM);
            flp.setMargins(lp.leftMargin, 0, lp.rightMargin, (int) (20 * d));
            ((ViewGroup) content).addView(row, flp);
        }
    }

    private void injectUsbRowIntoViewTree(Context ctx, View root, Dialog dlg, Activity act) {
        if (act != null) {
            injectUsbOptionIntoActivity(act, ctx.getClassLoader());
        }
    }

    private ViewGroup findUsbListContainer(View root) {
        List<TextView> matches = new ArrayList<>();
        collectMatchingTexts(root, matches);
        XposedBridge.log("HyperNetworkShortcut USB text matches: " + matches.size());
        if (matches.size() < 2) return null;

        ViewGroup parent = matches.get(0).getParent() instanceof ViewGroup
                ? (ViewGroup) matches.get(0).getParent() : null;
        while (parent != null) {
            int hitChildren = 0;
            for (int i = 0; i < parent.getChildCount(); i++) {
                View child = parent.getChildAt(i);
                for (TextView tv : matches) {
                    if (isDescendant(child, tv)) {
                        hitChildren++;
                        break;
                    }
                }
            }
            if (hitChildren >= 2) {
                XposedBridge.log("HyperNetworkShortcut USB parent: " + parent.getClass().getName()
                        + " children=" + parent.getChildCount());
                return parent;
            }
            parent = parent.getParent() instanceof ViewGroup ? (ViewGroup) parent.getParent() : null;
        }
        return null;
    }

    private void collectMatchingTexts(View v, List<TextView> out) {
        if (v instanceof TextView) {
            CharSequence cs = ((TextView) v).getText();
            if (cs != null) {
                String s = cs.toString();
                if (s.contains("Зарядка") || s.contains("Передача") || s.contains("Обратная")
                        || s.contains("Charging") || s.contains("File transfer") || s.contains("PTP")) {
                    out.add((TextView) v);
                }
            }
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                collectMatchingTexts(vg.getChildAt(i), out);
            }
        }
    }

    private boolean isDescendant(View ancestor, View target) {
        View cur = target;
        while (cur != null) {
            if (cur == ancestor) return true;
            cur = cur.getParent() instanceof View ? (View) cur.getParent() : null;
        }
        return false;
    }

    private LinearLayout buildUsbRow(Context ctx, ViewGroup parent, boolean active) {
        float d = ctx.getResources().getDisplayMetrics().density;
        int count = parent.getChildCount();
        View sample = count > 0 ? parent.getChildAt(count - 1) : null;
        View prev = count > 1 ? parent.getChildAt(count - 2) : null;

        View card = sample;
        if (sample instanceof ViewGroup && ((ViewGroup) sample).getChildCount() == 1) {
            View inner = ((ViewGroup) sample).getChildAt(0);
            if (inner != null && inner.getWidth() > 0) {
                card = inner;
            }
        }

        int sideMargin = (int) (16 * d);
        int gapBetweenCards = (int) (10 * d);
        if (prev != null && sample != null && sample.getTop() > prev.getBottom()) {
            gapBetweenCards = sample.getTop() - prev.getBottom();
        }
        int bottomMargin = (int) (16 * d);
        int rowHeight = card != null && card.getHeight() > 0 ? card.getHeight() : (int) (58 * d);
        int padH = (int) (16 * d);

        if (card != null && card.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams cmp = (ViewGroup.MarginLayoutParams) card.getLayoutParams();
            if (cmp.leftMargin > 0) sideMargin = cmp.leftMargin;
            if (cmp.topMargin + cmp.bottomMargin > 0) {
                gapBetweenCards = cmp.topMargin + cmp.bottomMargin;
            }
        }
        if (sample != null && sample.getPaddingLeft() > 0 && sideMargin == (int) (16 * d)) {
            sideMargin = sample.getPaddingLeft();
        }
        if (card != null && card.getPaddingLeft() > 0) {
            padH = card.getPaddingLeft();
        }

        int iconSize = (int) (24 * d);
        int iconToTextGap = (int) (18 * d);
        if (sample != null && card != null) {
            TextView sampleTitle = findFirstTextView(sample);
            if (sampleTitle != null) {
                int[] cardLoc = new int[2];
                int[] textLoc = new int[2];
                card.getLocationOnScreen(cardLoc);
                sampleTitle.getLocationOnScreen(textLoc);
                int relTextX = textLoc[0] - cardLoc[0];
                int computedGap = relTextX - padH - iconSize;
                if (computedGap >= (int) (8 * d) && computedGap <= (int) (40 * d)) {
                    iconToTextGap = computedGap;
                }
            }
        }

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, rowHeight);
        lp.setMargins(sideMargin, gapBetweenCards, sideMargin, bottomMargin);
        row.setLayoutParams(lp);

        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(Color.WHITE);
        bg.setCornerRadius(16 * d);
        row.setBackground(bg);
        row.setPadding(padH, 0, padH, 0);

        ImageView icon = new ImageView(ctx);
        icon.setImageResource(android.R.drawable.ic_menu_share);
        int accent = Color.parseColor("#0D84FF");
        icon.setImageTintList(ColorStateList.valueOf(active ? accent : Color.parseColor("#4CAF50")));
        LinearLayout.LayoutParams iconLp = new LinearLayout.LayoutParams(iconSize, iconSize);
        iconLp.setMarginEnd(iconToTextGap);
        row.addView(icon, iconLp);

        TextView label = new TextView(ctx);
        label.setText("USB модем");
        label.setTextSize(16f);
        label.setTextColor(active ? accent : Color.parseColor("#1A1A1A"));
        if (active) label.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams textLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(label, textLp);

        if (active) {
            TextView check = new TextView(ctx);
            check.setText("✓");
            check.setTextSize(18f);
            check.setTextColor(accent);
            row.addView(check);
        }
        return row;
    }

    private TextView findFirstTextView(View v) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            if (t != null && t.length() > 1) return (TextView) v;
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                TextView found = findFirstTextView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private void clearNativeUsbSelection(View v) {
        if (v == null || USB_ROW_TAG.equals(v.getTag())) return;
        if (v instanceof TextView) {
            TextView tv = (TextView) v;
            CharSequence t = tv.getText();
            if (t != null) {
                String s = t.toString();
                if (s.equals("✓") || s.equals("✔")) {
                    tv.setVisibility(View.INVISIBLE);
                } else if (s.contains("Зарядка") || s.contains("Передача") || s.contains("Обратная")
                        || s.contains("Charging") || s.contains("File transfer") || s.contains("PTP")) {
                    tv.setTextColor(Color.parseColor("#1A1A1A"));
                    tv.setTypeface(Typeface.DEFAULT);
                }
            }
        } else if (v instanceof ImageView) {
            ImageView iv = (ImageView) v;
            int w = iv.getWidth();
            int h = iv.getHeight();
            if (w > 0 && h > 0 && w <= 72 && h <= 72 && iv.getLeft() > 500) {
                iv.setVisibility(View.INVISIBLE);
            }
        } else if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                clearNativeUsbSelection(vg.getChildAt(i));
            }
        }
    }

    private boolean isUsbTetheringActive() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            for (String prop : new String[]{"sys.usb.state", "sys.usb.config", "persist.sys.usb.config"}) {
                String val = (String) get.invoke(null, prop, "");
                if (val != null && val.contains("rndis")) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}

        try {
            java.util.Enumeration<java.net.NetworkInterface> en =
                    java.net.NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                java.net.NetworkInterface ni = en.nextElement();
                String name = ni.getName();
                if (ni.isUp() && name != null
                        && (name.startsWith("rndis") || name.startsWith("usb"))) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private void enableUsbTethering(Context ctx, Dialog dlg, Activity act) {
        new Thread(() -> {
            boolean started = false;
            try {
                Object tm = ctx.getSystemService("tethering");
                if (tm != null) {
                    Class<?> builderCls = Class.forName("android.net.TetheringManager$TetheringRequest$Builder");
                    Object builder = builderCls.getConstructor(int.class).newInstance(TETHERING_USB);
                    Object req = builderCls.getMethod("build").invoke(builder);
                    Class<?> cbCls = Class.forName("android.net.TetheringManager$StartTetheringCallback");
                    Object cb = Proxy.newProxyInstance(
                            cbCls.getClassLoader(),
                            new Class<?>[]{cbCls},
                            (p, m, a) -> null
                    );
                    Executor exec = Runnable::run;
                    tm.getClass().getMethod("startTethering", req.getClass(), Executor.class, cbCls)
                            .invoke(tm, req, exec, cb);
                    started = true;
                }
            } catch (Throwable t) {
                XposedBridge.log("HyperNetworkShortcut TetheringManager fallback: " + t);
            }

            if (!started) {
                try {
                    ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
                    XposedHelpers.callMethod(cm, "startTethering", TETHERING_USB, false, null);
                    started = true;
                } catch (Throwable t) {
                    XposedBridge.log("HyperNetworkShortcut ConnectivityManager fallback: " + t);
                }
            }

            if (!started) {
                try {
                    Object usb = ctx.getSystemService(Context.USB_SERVICE);
                    XposedHelpers.callMethod(usb, "setCurrentFunctions", USB_FUNCTION_RNDIS);
                } catch (Throwable t) {
                    XposedBridge.log("HyperNetworkShortcut UsbManager error: " + t);
                }
            }
        }).start();

        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                if (dlg != null && dlg.isShowing()) dlg.dismiss();
            } catch (Throwable ignored) {}
            try {
                if (act != null && !act.isFinishing()) act.finish();
            } catch (Throwable ignored) {}
        });
    }

    private void hookTargetClass(Class<?> cls, ClassLoader cl) {
        if (cls == null) return;
        synchronized (hookedClasses) {
            if (!hookedClasses.add(cls.getName())) return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        for (String m : new String[]{"onCreate", "onCreatePreferences", "onResume"}) {
            XposedBridge.hookAllMethods(cls, m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object self = param.thisObject;
                    injectOptions(self, cl);
                    main.postDelayed(() -> injectOptions(self, cl), 150L);
                    main.postDelayed(() -> injectOptions(self, cl), 400L);
                }
            });
        }
    }

    private void injectOptions(Object target, ClassLoader cl) {
        try {
            Object screen = findPreferenceScreen(target, 0);
            if (screen == null) return;
            if (callSafe(screen, "findPreference", "only_5g_nr") != null) return;

            Context ctx = (Context) callSafe(screen, "getContext");
            if (ctx == null && target instanceof Context) ctx = (Context) target;
            if (ctx == null) return;

            Object container = findContainer(screen);
            Class<?> prefCls = findPrefClass(cl, container);
            if (prefCls == null) return;

            int subId = extractSubId(target);
            Object p5 = addOption(ctx, target, container, prefCls, "only_5g_nr", "Только 5G", subId, MASK_NR_ONLY, 100);
            Object p4 = addOption(ctx, target, container, prefCls, "only_4g_lte", "Только 4G", subId, MASK_LTE_ONLY, 101);
            Object p3 = addOption(ctx, target, container, prefCls, "only_3g_umts", "Только 3G", subId, MASK_3G_ONLY, 102);

            syncCheckedState(ctx, container, subId, p5, p4, p3);
        } catch (Throwable t) {
            XposedBridge.log("HyperNetworkShortcut inject error: " + t);
        }
    }

    private void syncCheckedState(Context ctx, Object container, int subId, Object p5, Object p4, Object p3) {
        new Thread(() -> {
            long current = readCurrentMask(ctx, subId);
            new Handler(Looper.getMainLooper()).post(() -> {
                boolean is5 = current == MASK_NR_ONLY;
                boolean is4 = current == MASK_LTE_ONLY;
                boolean is3 = current == MASK_3G_ONLY;
                if (is5 || is4 || is3) {
                    uncheckNativeItems(container);
                }
                callSafe(p5, "setChecked", is5);
                callSafe(p4, "setChecked", is4);
                callSafe(p3, "setChecked", is3);
            });
        }).start();
    }

    private long readCurrentMask(Context ctx, int subId) {
        try {
            TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
            if (tm == null) return -1L;
            TelephonyManager subTm = SubscriptionManager.isValidSubscriptionId(subId)
                    ? tm.createForSubscriptionId(subId) : tm;
            Object res = XposedHelpers.callMethod(subTm, "getAllowedNetworkTypesForReason", REASON_USER);
            if (res instanceof Long) return (Long) res;
        } catch (Throwable ignored) {}
        return -1L;
    }

    private void uncheckNativeItems(Object container) {
        Object cnt = callSafe(container, "getPreferenceCount");
        if (!(cnt instanceof Integer)) return;
        for (int i = 0; i < (Integer) cnt; i++) {
            Object item = callSafe(container, "getPreference", i);
            Object key = callSafe(item, "getKey");
            if (!"only_5g_nr".equals(key) && !"only_4g_lte".equals(key) && !"only_3g_umts".equals(key)) {
                callSafe(item, "setChecked", false);
            }
        }
    }

    private Object findPreferenceScreen(Object obj, int depth) {
        if (obj == null || depth > 2) return null;
        if (obj.getClass().getName().endsWith("PreferenceScreen")) return obj;

        Object s = callSafe(obj, "getPreferenceScreen");
        if (s != null) return s;

        Object pm = callSafe(obj, "getPreferenceManager");
        if (pm != null) {
            s = callSafe(pm, "getPreferenceScreen");
            if (s != null) return s;
        }

        for (String fmName : new String[]{"getSupportFragmentManager", "getFragmentManager"}) {
            Object fm = callSafe(obj, fmName);
            Object list = callSafe(fm, "getFragments");
            if (list instanceof List<?>) {
                for (Object frag : (List<?>) list) {
                    s = findPreferenceScreen(frag, depth + 1);
                    if (s != null) return s;
                }
            }
        }

        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(obj);
                    if (v == null) continue;
                    String n = v.getClass().getName();
                    if (n.contains("PreferenceScreen") || n.contains("Fragment") || n.contains("PreferenceCategory")) {
                        s = findPreferenceScreen(v, depth + 1);
                        if (s != null) return s;
                        if (n.contains("PreferenceCategory")) return v;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return null;
    }

    private Object callSafe(Object target, String method, Object... args) {
        if (target == null) return null;
        try {
            return XposedHelpers.callMethod(target, method, args);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Object findContainer(Object screen) {
        Object cnt = callSafe(screen, "getPreferenceCount");
        if (cnt instanceof Integer) {
            for (int i = 0; i < (Integer) cnt; i++) {
                Object child = callSafe(screen, "getPreference", i);
                if (child != null && child.getClass().getName().contains("Category")) {
                    return child;
                }
            }
        }
        return screen;
    }

    private Class<?> findPrefClass(ClassLoader cl, Object container) {
        Object cnt = callSafe(container, "getPreferenceCount");
        if (cnt instanceof Integer && (Integer) cnt > 0) {
            Object first = callSafe(container, "getPreference", 0);
            if (first != null) return first.getClass();
        }
        String[] candidates = {
                "miuix.preference.RadioButtonPreference",
                "miuix.preference.SingleChoicePreference",
                "androidx.preference.Preference",
                "android.preference.Preference"
        };
        for (String n : candidates) {
            Class<?> c = XposedHelpers.findClassIfExists(n, cl);
            if (c != null) return c;
        }
        return null;
    }

    private Object createPrefInstance(Class<?> prefCls, Context ctx) {
        try {
            return XposedHelpers.newInstance(prefCls, ctx);
        } catch (Throwable ignored) {
            return XposedHelpers.newInstance(prefCls, ctx, null);
        }
    }

    private void bindClick(Object pref, Runnable action) throws Throwable {
        for (Method m : pref.getClass().getMethods()) {
            if (m.getName().equals("setOnPreferenceClickListener") && m.getParameterCount() == 1) {
                Class<?> lCls = m.getParameterTypes()[0];
                Object proxy = Proxy.newProxyInstance(
                        lCls.getClassLoader(),
                        new Class<?>[]{lCls},
                        (p, method, args) -> {
                            if ("onPreferenceClick".equals(method.getName())) {
                                action.run();
                                return true;
                            }
                            return false;
                        }
                );
                m.invoke(pref, proxy);
                break;
            }
        }
    }

    private int extractSubId(Object target) {
        for (String f : new String[]{"mSubId", "subId"}) {
            try {
                return XposedHelpers.getIntField(target, f);
            } catch (Throwable ignored) {}
        }
        Object args = callSafe(target, "getArguments");
        if (args instanceof Bundle) {
            Bundle b = (Bundle) args;
            int s = b.getInt("android.provider.extra.SUB_ID",
                    b.getInt("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID));
            if (SubscriptionManager.isValidSubscriptionId(s)) return s;
        }
        if (target instanceof Activity) {
            Intent in = ((Activity) target).getIntent();
            if (in != null) {
                int s = in.getIntExtra("android.provider.extra.SUB_ID",
                        in.getIntExtra("subscription", SubscriptionManager.INVALID_SUBSCRIPTION_ID));
                if (SubscriptionManager.isValidSubscriptionId(s)) return s;
            }
        }
        return SubscriptionManager.getDefaultDataSubscriptionId();
    }

    private Object addOption(
            Context ctx,
            Object target,
            Object container,
            Class<?> prefCls,
            String key,
            String title,
            int subId,
            long mask,
            int order
    ) throws Throwable {
        Object pref = createPrefInstance(prefCls, ctx);
        callSafe(pref, "setKey", key);
        callSafe(pref, "setTitle", title);
        callSafe(pref, "setOrder", order);
        callSafe(pref, "setChecked", false);

        bindClick(pref, () -> {
            uncheckNativeItems(container);
            applyMaskAndClose(ctx, target, subId, mask);
        });
        XposedHelpers.callMethod(container, "addPreference", pref);
        return pref;
    }

    private void applyMaskAndClose(Context ctx, Object target, int subId, long mask) {
        new Thread(() -> {
            try {
                TelephonyManager tm = ctx.getSystemService(TelephonyManager.class);
                if (tm == null) return;
                TelephonyManager subTm = SubscriptionManager.isValidSubscriptionId(subId)
                        ? tm.createForSubscriptionId(subId) : tm;
                XposedHelpers.callMethod(subTm, "setAllowedNetworkTypesForReason", REASON_USER, mask);
                XposedBridge.log("HyperNetworkShortcut applied mask: " + mask + " subId=" + subId);
            } catch (Throwable t) {
                XposedBridge.log("HyperNetworkShortcut setAllowedNetworkTypes error: " + t);
            }
        }).start();

        if (target instanceof Activity) {
            ((Activity) target).finish();
        }
    }
}

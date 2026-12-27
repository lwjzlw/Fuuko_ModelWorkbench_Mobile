package io.github.fuuko.mwlocal;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONObject;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/** No IPC commands. Manual gestures and the native task grant are mutually exclusive. */
public final class PhoneControl extends AccessibilityService {
    private static volatile PhoneControl service;
    private static final String[] ACTIONS = {"back", "home", "recents", "tap", "swipe"};
    private static final String[] LABELS = {"返回", "回到主屏幕", "最近任务", "点击", "滑动"};

    static boolean connected() { return service != null; }
    boolean available() { return service == this && pending == null && unlocked(this); }

    // Called only by the native grant holder on the Mobile worker pool.
    static JSONObject runTask(String taskId, String targetPackage, long expiresElapsedRealtime,
                              boolean allowScreenshot, JSONObject args, AtomicBoolean cancelled) throws Exception {
        PhoneControl s = service;
        if (s == null) throw new IllegalStateException("请先在系统无障碍设置启用「MW 手机操控」");
        return ScreenTask.run(s, taskId, targetPackage, expiresElapsedRealtime, allowScreenshot, args, cancelled);
    }

    static void endTask(String taskId) { ScreenTask.end(taskId); }

    static final class Action {
        final String name, label;
        final float[] points;

        Action(String name, JSONObject args) {
            int index = 0;
            while (index < ACTIONS.length && !ACTIONS[index].equals(name)) index++;
            if (index == ACTIONS.length) throw new IllegalArgumentException("不支持的手机操作");
            this.name = name;
            label = LABELS[index];
            int count = name.equals("tap") ? 2 : name.equals("swipe") ? 4 : 0;
            points = new float[count];
            if (args == null) return; // Manual gestures are drawn on the preview.
            String[] keys = {"x", "y", "endX", "endY"};
            if (args.length() != count + 1) throw new IllegalArgumentException("请核对操作和坐标");
            for (int i = 0; i < count; i++) {
                Object n = args.opt(keys[i]);
                double value = n instanceof Number ? ((Number)n).doubleValue() : Double.NaN;
                if (!(value >= 0 && value <= 100))
                    throw new IllegalArgumentException("坐标需为 0 到 100 的百分比");
                points[i] = (float)value;
            }
            if (count == 4 && points[0] == points[2] && points[1] == points[3])
                throw new IllegalArgumentException("滑动起点和终点不能相同");
        }

        String describe() {
            if (points.length == 0) return label;
            String s = label + " (" + points[0] + "%, " + points[1] + "%)";
            return points.length == 2 ? s : s + " → (" + points[2] + "%, " + points[3] + "%)";
        }
    }

    private static void tip(Context c, String message) {
        Toast.makeText(c, message, Toast.LENGTH_SHORT).show();
    }

    private static boolean unlocked(Context c) {
        return c.getSystemService(PowerManager.class).isInteractive()
            && !c.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    static void open(Activity a, JSONObject request) {
        if (Looper.myLooper() != Looper.getMainLooper() || a.isFinishing() || a.isDestroyed()
                || !a.hasWindowFocus() || !unlocked(a))
            throw new IllegalArgumentException("请在解锁后回到 Mobile 再操作");
        Action action = request.length() == 0 ? null : new Action(request.optString("action"), request);
        PhoneControl s = service;
        if (s == null) {
            new AlertDialog.Builder(a).setTitle("手机操控未开启")
                .setMessage("在系统无障碍设置中选择「MW 手机操控」。手动操作每次预览，任务授权可让模型在指定应用中读取文字和控件、连续操作。允许截图后，目标窗口的图片也会发给模型。\n\n请避开私人内容、支付和登录。返回后重新选择操作，可随时从这里停用。")
                .setNegativeButton("取消", null).setPositiveButton("无障碍设置", (d, w) -> {
                    try { a.startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); }
                    catch (RuntimeException e) { tip(a, "请手动打开系统无障碍设置"); }
                }).show();
            return;
        }
        ScreenTask.stop(s);
        if (s.pending != null) s.clear();
        if (action != null) s.confirm(a, action, true);
        else new AlertDialog.Builder(a).setTitle("手机操控 · 仅一次")
            .setItems(LABELS, (d, i) -> s.confirm(a, new Action(ACTIONS[i], null), false))
            .setNegativeButton("取消", null).setNeutralButton("停用服务", (d, w) -> {
                if (s == service) { s.clear(); s.disableSelf(); }
            }).show();
    }

    private void confirm(Activity a, Action action, boolean suggested) {
        boolean direct = action.name.equals("home") || action.name.equals("recents");
        AlertDialog dialog = new AlertDialog.Builder(a)
            .setTitle((suggested ? "建议操作 · " : "仅一次 · ") + (suggested ? action.describe() : action.label))
            .setMessage(direct ? "由系统执行一次，当前应用将退到后台。" :
                "请在 45 秒内切到目标应用，点「预览」。" +
                (action.points.length == 0 ? "" : suggested ? "先核对标记的位置。" : "在预览层点选位置或画出滑动路径。") +
                "\n\n核对应用和画面后长按执行。请避开登录、支付和授权页面，MW 无法识别所有敏感操作。")
            .setNegativeButton("取消", null)
            .setPositiveButton(direct ? "执行一次" : "选择目标应用", null).show();
        Button button = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        button.setFilterTouchesWhenObscured(true);
        button.setOnClickListener(v -> {
            if (!dialog.getWindow().getDecorView().hasWindowFocus() || a.isFinishing()
                    || a.isDestroyed() || service != this || !unlocked(a)) return;
            dialog.dismiss();
            if (direct) navigate(action.name.equals("home") ? GLOBAL_ACTION_HOME : GLOBAL_ACTION_RECENTS);
            else arm(action, suggested);
        });
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable timeout = () -> { clear(); tip(this, "操作超时，已取消"); };
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) { clear(); }
    };
    private Action pending;
    private boolean supplied;
    private View overlay;
    private Button preview;
    private String target;
    private long deadline;

    @Override public void onServiceConnected() { service = this; }
    @Override public void onInterrupt() { ScreenTask.stop(this); clear(); }
    @Override public void onConfigurationChanged(Configuration c) {
        super.onConfigurationChanged(c); ScreenTask.stop(this); clear();
    }
    @Override public boolean onUnbind(Intent intent) {
        ScreenTask.stop(this);
        clear();
        if (service == this) service = null;
        return super.onUnbind(intent);
    }
    @Override public void onDestroy() {
        ScreenTask.stop(this);
        clear();
        if (service == this) service = null;
        super.onDestroy();
    }

    private void listen(boolean enabled) {
        AccessibilityServiceInfo info = getServiceInfo();
        if (info == null) throw new IllegalStateException();
        info.eventTypes = enabled ? AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED : 0;
        setServiceInfo(info);
    }

    private void removeOverlay() {
        if (overlay != null) {
            getSystemService(WindowManager.class).removeViewImmediate(overlay);
            overlay = null;
        }
    }

    private void clear() {
        if (pending == null) return;
        handler.removeCallbacks(timeout);
        pending = null;
        target = null;
        preview = null;
        try { unregisterReceiver(screenOff); } catch (IllegalArgumentException ignored) { /* Not registered. */ }
        try { removeOverlay(); } catch (RuntimeException ignored) { overlay = null; }
        try { listen(false); } catch (RuntimeException ignored) { /* May already be unbound. */ }
    }

    private void showOverlay(View view, int size) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(size, size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        getSystemService(WindowManager.class).addView(view, p);
        overlay = view;
    }

    private LinearLayout bar() {
        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackgroundColor(0xff163732);
        Button cancel = new Button(this);
        cancel.setText("取消");
        cancel.setOnClickListener(v -> clear());
        row.addView(cancel);
        return row;
    }

    private void arm(Action action, boolean suggested) {
        ScreenTask.stop(this);
        clear();
        pending = action;
        supplied = suggested;
        deadline = SystemClock.elapsedRealtime() + 45000;
        try {
            registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
            listen(true);
            LinearLayout row = bar();
            preview = new Button(this);
            preview.setText("MW · 请切换应用");
            preview.setEnabled(false);
            preview.setFilterTouchesWhenObscured(true);
            preview.setOnClickListener(v -> {
                if (v != preview || target == null || !ready()) return;
                try {
                    removeOverlay();
                    preview = null;
                    showOverlay(new Preview(), WindowManager.LayoutParams.MATCH_PARENT);
                } catch (RuntimeException e) { clear(); tip(this, "未能显示预览，已取消"); }
            });
            row.addView(preview);
            showOverlay(row, WindowManager.LayoutParams.WRAP_CONTENT);
            handler.postDelayed(timeout, 45000);
        } catch (RuntimeException e) { clear(); tip(this, "未能打开操控浮层"); }
    }

    private boolean ready() {
        return service == this && pending != null && unlocked(this) && SystemClock.elapsedRealtime() < deadline;
    }

    // This filters known sensitive targets. It cannot tell what a control in a third-party app does.
    static boolean allowed(String pkg, String cls, boolean full, boolean password) {
        if (!full || password || pkg.isEmpty() || cls.isEmpty() || pkg.equals("android")) return false;
        String name = (pkg + "/" + cls).toLowerCase(Locale.ROOT);
        for (String word : new String[]{"systemui", "launcher", "permission", "installer", "settings",
                "security", "credential", "keyguard", "lockscreen", "auth", "login", "signin", "password",
                "wallet", "pay", "bank", "tencent.mm", "termux", "inputmethod", "biometric", "dialog"})
            if (name.contains(word)) return false;
        return true;
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        ScreenTask.observe(this, event);
        if (pending == null || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return;
        if (!ready() || preview == null) { clear(); return; }
        String pkg = event.getPackageName() == null ? "" : event.getPackageName().toString();
        String cls = event.getClassName() == null ? "" : event.getClassName().toString();
        target = !pkg.equals(getPackageName()) && allowed(pkg, cls, event.isFullScreen(), event.isPassword())
            ? pkg : null;
        preview.setEnabled(target != null);
        preview.setText(target != null ? "MW · 预览" : "MW · 请切换应用");
    }

    private void navigate(int action) {
        if (!performGlobalAction(action)) tip(this, "系统未执行此操作");
    }

    private final class Preview extends FrameLayout {
        final float[] points = pending.points.clone();
        final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        final Button execute;
        boolean marked = supplied || points.length == 0;
        long down = -1;

        Preview() {
            super(PhoneControl.this);
            setWillNotDraw(false);
            setFilterTouchesWhenObscured(true);
            LinearLayout row = bar();
            TextView info = new TextView(getContext());
            info.setText("MW · " + pending.label + (points.length == 4 ? "  绿 → 橙" : "") + "\n" + target);
            info.setTextColor(Color.WHITE);
            info.setTextSize(13);
            row.addView(info, new LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1));
            execute = new Button(getContext());
            execute.setText("长按执行");
            execute.setFilterTouchesWhenObscured(true);
            execute.setOnTouchListener((v, e) -> {
                boolean obscured = (e.getFlags() & MotionEvent.FLAG_WINDOW_IS_OBSCURED) != 0 ||
                    (Build.VERSION.SDK_INT >= 29 && (e.getFlags() & MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0);
                if (obscured || e.getPointerCount() != 1 || e.getX() < 0 || e.getY() < 0
                        || e.getX() >= v.getWidth() || e.getY() >= v.getHeight()) down = -1;
                else if (e.getAction() == MotionEvent.ACTION_DOWN) down = e.getEventTime();
                else if (e.getAction() == MotionEvent.ACTION_UP && down >= 0) {
                    if (e.getEventTime() - down >= 650) runOnce();
                    else tip(getContext(), "按住约一秒后松开");
                    down = -1;
                } else if (e.getAction() == MotionEvent.ACTION_CANCEL) down = -1;
                v.setPressed(down >= 0);
                return true;
            });
            row.addView(execute);
            addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP));
            refresh();
        }

        private void refresh() {
            LayoutParams p = (LayoutParams)getChildAt(0).getLayoutParams();
            p.gravity = marked && points.length > 0 && points[1] < 50 ? Gravity.BOTTOM : Gravity.TOP;
            getChildAt(0).setLayoutParams(p);
            execute.setEnabled(marked);
            invalidate();
        }

        @Override public boolean onTouchEvent(MotionEvent e) {
            if (points.length == 0 || supplied || e.getPointerCount() != 1) return true;
            float x = e.getX() * 100 / getWidth(), y = e.getY() * 100 / getHeight();
            if (e.getAction() == MotionEvent.ACTION_DOWN) { points[0] = x; points[1] = y; }
            if (points.length == 4) { points[2] = x; points[3] = y; }
            marked = e.getAction() != MotionEvent.ACTION_CANCEL;
            refresh();
            return true;
        }

        private float px(int i) { return points[i] * ((i & 1) == 0 ? getWidth() : getHeight()) / 100; }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!marked || points.length == 0) return;
            float unit = getResources().getDisplayMetrics().density;
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeWidth(3 * unit);
            pen.setColor(0xff00b997);
            canvas.drawCircle(px(0), px(1), 14 * unit, pen);
            if (points.length == 4) {
                canvas.drawLine(px(0), px(1), px(2), px(3), pen);
                pen.setColor(0xffffa631);
                canvas.drawCircle(px(2), px(3), 10 * unit, pen);
            }
        }

        private void runOnce() {
            if (overlay != this || !isAttachedToWindow() || !marked || target == null || !ready()) {
                clear(); return;
            }
            if (points.length == 0) { clear(); navigate(GLOBAL_ACTION_BACK); return; }
            float margin = 14 * getResources().getDisplayMetrics().density;
            for (int i = 0; i < points.length; i += 2) {
                if (px(i) < margin || px(i) > getWidth() - margin ||
                        px(i+1) < margin || px(i+1) > getHeight() - margin) {
                    tip(getContext(), "请避开屏幕边缘"); return;
                }
            }
            int[] origin = new int[2];
            getLocationOnScreen(origin);
            Path path = new Path();
            path.moveTo(origin[0] + px(0), origin[1] + px(1));
            if (points.length == 4) {
                if (Math.hypot(px(2) - px(0), px(3) - px(1)) < margin) {
                    tip(getContext(), "请拉开滑动起点和终点"); return;
                }
                path.lineTo(origin[0] + px(2), origin[1] + px(3));
            }
            GestureDescription gesture = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(path, 0, points.length == 2 ? 70 : 320)).build();
            // The system can still route input to the overlay during this ACTION_UP.
            // Keep watching for target changes while its input surface is being removed.
            Action token = pending;
            try { removeOverlay(); }
            catch (RuntimeException e) { clear(); tip(getContext(), "未能关闭预览，已取消"); return; }
            handler.postDelayed(() -> {
                if (token != pending) return;
                if (!ready() || target == null || overlay != null) { clear(); return; }
                try {
                    if (!dispatchGesture(gesture, new GestureResultCallback() {
                        @Override public void onCancelled(GestureDescription g) { tip(getContext(), "系统取消了手势"); }
                    }, null)) tip(getContext(), "系统未接受手势");
                } finally { clear(); }
            }, 90);
        }
    }
}

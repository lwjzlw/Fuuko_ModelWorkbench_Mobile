package io.github.fuuko.mwlocal;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;

import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/** One task at a time. Android owns revocation, even between model calls or service reconnects. */
@SuppressWarnings("deprecation")
final class ScreenTask {
    private static final AtomicBoolean BUSY = new AtomicBoolean();
    private static final Map<String, Long> REVOKED = new HashMap<>();
    private static volatile ScreenTask current;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final String id;
    private final long expiry;
    private final boolean pictures;
    final PhoneControl host;
    final String pkg;
    final boolean qq;
    private volatile boolean stopped;
    private volatile int sensitiveWindow = -1;
    private volatile AtomicBoolean cancelled;
    private Button stop;
    private String previous;
    private int count;

    private ScreenTask(PhoneControl host, String id, String pkg, long expiry, boolean pictures) {
        this.host = host;
        this.id = id;
        this.pkg = pkg;
        this.expiry = expiry;
        this.pictures = pictures;
        qq = ScreenPolicy.isQQ(pkg);
    }

    static JSONObject run(PhoneControl service, String token, String target, long expiry,
                          boolean screenshots, JSONObject args, AtomicBoolean cancelled) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) throw new IllegalStateException("操控需要后台线程");
        if (!ScreenPolicy.grant(token, target, service.getPackageName(), SystemClock.elapsedRealtime(), expiry))
            throw new IllegalArgumentException("授权已到期或目标应用不受支持");
        ScreenPolicy.Command command = new ScreenPolicy.Command(args, ScreenPolicy.isQQ(target));
        if (!BUSY.compareAndSet(false, true)) throw new IllegalStateException("请等待上一项手机操作结束");
        try {
            ScreenTask task;
            synchronized (REVOKED) {
                long now = SystemClock.elapsedRealtime();
                REVOKED.entrySet().removeIf(e -> e.getValue() <= now);
                if (REVOKED.containsKey(token)) throw new IllegalStateException("该任务的手机操控已停止");
                task = current;
                if (task == null) {
                    current = task = new ScreenTask(service, token, target, expiry, screenshots);
                } else if (task.host != service || !task.id.equals(token) || !task.pkg.equals(target)
                        || task.expiry != expiry || task.pictures != screenshots)
                    throw new IllegalStateException("另一任务正在使用手机操控");
                task.cancelled = cancelled;
            }
            try {
                if (++task.count == 1) task.attach();
                if (task.count > 150) {
                    end(token);
                    throw new IllegalStateException("手机操控已达本次上限");
                }
                task.check();
                return task.execute(command);
            } finally {
                if (cancelled.get() || !service.available() || SystemClock.elapsedRealtime() >= expiry)
                    end(token);
            }
        } finally { BUSY.set(false); }
    }

    static void end(String id) {
        if (id == null || id.isEmpty()) return;
        ScreenTask task;
        synchronized (REVOKED) {
            task = current;
            // A delayed worker must not reopen a revoked task with a still-valid native token.
            long now = SystemClock.elapsedRealtime();
            REVOKED.entrySet().removeIf(e -> e.getValue() <= now);
            REVOKED.put(id, now + ScreenPolicy.MAX_MILLIS);
            if (task == null || !task.id.equals(id)) return;
            task.stopped = true;
            current = null;
        }
        if (Looper.myLooper() == Looper.getMainLooper()) task.detach();
        else task.ui.post(task::detach);
    }

    static void stop(PhoneControl host) {
        ScreenTask task = current;
        if (task != null && task.host == host) end(task.id);
    }

    static void observe(PhoneControl host, AccessibilityEvent event) {
        ScreenTask task = current;
        if (task == null || task.host != host || event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || !task.pkg.equals(String.valueOf(event.getPackageName()))) return;
        String type = String.valueOf(event.getClassName());
        if (event.isPassword() || ScreenPolicy.sensitiveActivity(type))
            task.sensitiveWindow = event.getWindowId();
        else if (type.endsWith("Activity")) task.sensitiveWindow = -1;
    }

    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) { end(id); }
    };
    private final Runnable timeout = this::expire;
    private void expire() { end(id); }

    private void attach() throws Exception {
        CompletableFuture<Boolean> ready = new CompletableFuture<>();
        ui.post(() -> {
            try {
                check();
                host.registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
                AccessibilityServiceInfo info = host.getServiceInfo();
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                    | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS;
                info.packageNames = new String[]{pkg};
                info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED;
                host.setServiceInfo(info);
                stop = new Button(host);
                stop.setText("MW · 停止操控");
                stop.setTextSize(12);
                stop.setTextColor(0xffffffff);
                stop.setBackgroundColor(0xff125045);
                stop.setFilterTouchesWhenObscured(true);
                stop.setOnClickListener(v -> end(id));
                WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_SECURE,
                    PixelFormat.TRANSLUCENT);
                params.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                host.getSystemService(WindowManager.class).addView(stop, params);
                ui.postDelayed(timeout, Math.max(0, expiry - SystemClock.elapsedRealtime()));
                ready.complete(true);
            } catch (Exception e) { ready.completeExceptionally(e); }
        });
        try { ready.get(4, TimeUnit.SECONDS); }
        catch (Exception e) { end(id); throw new IllegalStateException("无法启用任务操控或停止按钮，请检查无障碍服务"); }
    }

    private void detach() {
        ui.removeCallbacks(timeout);
        try { host.unregisterReceiver(screenOff); } catch (RuntimeException ignored) {}
        if (stop != null) {
            try { host.getSystemService(WindowManager.class).removeViewImmediate(stop); }
            catch (RuntimeException ignored) {}
            stop = null;
        }
        ScreenTask next = current;
        if (next != null && next.host == host) return;
        try {
            AccessibilityServiceInfo info = host.getServiceInfo();
            info.flags &= ~(AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS);
            info.packageNames = null;
            info.eventTypes = 0;
            host.setServiceInfo(info);
        } catch (RuntimeException ignored) { /* The service may already be unbound. */ }
    }

    boolean sensitive(int window) { return sensitiveWindow == window; }

    void check() {
        if (stopped || current != this || cancelled.get() || Thread.currentThread().isInterrupted()
                || SystemClock.elapsedRealtime() >= expiry || !host.available())
            throw new IllegalStateException("操控已停止、超时或手机已锁定");
    }

    private String foreground(int window) {
        check();
        AccessibilityNodeInfo root = host.getRootInActiveWindow();
        if (root == null) return "";
        try {
            if (window >= 0 && root.getWindowId() != window) return "";
            return String.valueOf(root.getPackageName());
        } finally { root.recycle(); }
    }

    void requireWindow(int window) {
        if (!pkg.equals(foreground(window)) || sensitive(window))
            throw new IllegalStateException("目标窗口已切换或受保护，已拒绝操作");
        check();
    }

    private JSONObject execute(ScreenPolicy.Command command) throws Exception {
        String action = command.action;
        JSONObject out = new JSONObject().put("ok", true).put("action", action).put("package", pkg);
        if (action.equals("launch") || action.equals("return_mw")) {
            String front = foreground(-1);
            if (!pkg.equals(front) && !host.getPackageName().equals(front))
                throw new IllegalStateException("前台已切换到其他应用，请先返回 MW 或授权目标");
            if (action.equals("return_mw")) {
                check();
                try {
                    if (!host.getPackageName().equals(front)) {
                        host.startActivity(new Intent().setClassName(host.getPackageName(), "io.github.fuuko.mw.PhoneActivity")
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                                | Intent.FLAG_ACTIVITY_SINGLE_TOP));
                        long deadline = SystemClock.elapsedRealtime() + 2400;
                        do {
                            Thread.sleep(120);
                            front = foreground(-1);
                        } while (!host.getPackageName().equals(front) && SystemClock.elapsedRealtime() < deadline);
                    }
                    if (!host.getPackageName().equals(front))
                        return out.put("ok", false).put("screenEnded", true).put("error", "请手动返回 Mobile 核对清单");
                    return out.put("accepted", true).put("screenEnded", true);
                } finally { end(id); }
            }
            if (!pkg.equals(front)) {
                Intent launch = host.getPackageManager().getLaunchIntentForPackage(pkg);
                if (launch == null || launch.getComponent() == null || !launch.getComponent().getPackageName().equals(pkg)
                        || ScreenPolicy.sensitiveActivity(launch.getComponent().getClassName()))
                    throw new IllegalArgumentException("未找到可用的目标应用启动入口");
                check();
                host.startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                return after(out, 3600);
            }
            return inspect(out);
        }
        if (action.equals("inspect")) return inspect(out);
        try (ScreenWindow window = ScreenWindow.read(this)) {
            if (action.equals("screenshot")) {
                if (!ScreenPolicy.snapshotAllowed(pictures, qq, window.storagePage(), Build.VERSION.SDK_INT))
                    throw new IllegalStateException("单窗口截图需 Android 14 以上并单独授权，QQ 只允许已识别的存储页面");
                String image = ScreenCapture.read(this, window.id);
                try (ScreenWindow fresh = ScreenWindow.read(this)) {
                    if (!fresh.signature.equals(window.signature))
                        throw new IllegalStateException("截图时目标界面变化，图像已丢弃");
                    check();
                    previous = fresh.signature;
                    return fresh.describe(out.put("image", image));
                }
            }
            if (!window.signature.equals(previous))
                throw new IllegalStateException("缺少近期界面或界面已变化，请先 inspect 再按新结果操作");
            previous = null;
            if (action.equals("back")) {
                requireWindow(window.id);
                if (!host.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
                    throw new IllegalStateException("系统未接受返回操作");
            } else window.perform(command);
        }
        return after(out, 1200);
    }

    private JSONObject inspect(JSONObject out) throws Exception {
        try (ScreenWindow window = ScreenWindow.read(this)) {
            check();
            previous = window.signature;
            return window.describe(out);
        }
    }

    private JSONObject after(JSONObject out, long wait) throws Exception {
        previous = null;
        out.put("accepted", true);
        long deadline = SystemClock.elapsedRealtime() + wait;
        Thread.sleep(340);
        while (true) {
            check();
            try { return inspect(out); }
            catch (IllegalStateException e) {
                check();
                if (SystemClock.elapsedRealtime() >= deadline)
                    return out.put("observed", false).put("warning", "系统已受理，请勿重复动作。" + e.getMessage());
                Thread.sleep(180);
            }
        }
    }

    <T> T await(CompletableFuture<T> result) throws Exception {
        long deadline = SystemClock.elapsedRealtime() + 4500;
        while (SystemClock.elapsedRealtime() < deadline) {
            check();
            try { return result.get(100, TimeUnit.MILLISECONDS); }
            catch (TimeoutException waiting) { /* Recheck task and screen state. */ }
            catch (ExecutionException e) { throw new IllegalStateException(e.getCause().getMessage()); }
        }
        throw new IllegalStateException("等待系统回执超时，先核对当前窗口再继续");
    }
}

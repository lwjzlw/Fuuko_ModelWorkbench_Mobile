package io.github.fuuko.mwlocal;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.os.Build;
import android.os.Environment;
import android.os.SystemClock;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.*;
import org.json.JSONObject;

import java.io.IOException;
import java.util.BitSet;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Invoked from an authorized Mobile worker. No paths, user choices or digests cross the bridge. */
final class QqCleanup {
    private final Activity activity;
    private final AtomicBoolean busy = new AtomicBoolean();
    private volatile boolean closed;
    private volatile Ticket current;

    private static final class Ticket {
        final String owner;
        QqPlan plan;
        Ticket(String task) { owner = task; }
    }
    private static final class Decision {
        final BitSet chosen;
        final boolean delete;
        Decision(BitSet selected, boolean permanent) {
            chosen = (BitSet)selected.clone();
            delete = permanent;
        }
    }

    QqCleanup(Activity activity) { this.activity = activity; }

    synchronized void revoke(String task) {
        if (current != null && current.owner.equals(task)) current = null;
    }
    synchronized void destroy() {
        closed = true;
        current = null;
    }
    private synchronized Ticket begin(String task) throws IOException {
        if (closed) throw new IOException("已离开手机工作区");
        current = new Ticket(task);
        return current;
    }
    private boolean unlocked() {
        return !activity.isDestroyed() && !activity.isFinishing()
            && !activity.getSystemService(KeyguardManager.class).isKeyguardLocked();
    }

    JSONObject call(String task, String name, JSONObject args, AtomicBoolean cancel) throws Exception {
        if (task == null || task.isEmpty() || cancel.get() || closed) throw new IOException("未授权或已停止");
        if (!busy.compareAndSet(false, true)) throw new IOException("请等当前 QQ 扫描或复核完成");
        try {
            if (name.equals("qq_scan") && args.length() == 0) {
                Ticket ticket = begin(task);
                BooleanSupplier stop = () -> cancel.get() || closed || ticket != current;
                QqScan scan;
                try {
                    scan = QqScan.scan(Environment.getExternalStorageDirectory().toPath(), stop);
                } catch (IOException | SecurityException e) {
                    throw new IOException(stop.getAsBoolean() ? "已停止扫描" : "无法读取手机共享存储");
                }
                if (stop.getAsBoolean()) throw new IOException("已停止扫描");
                ticket.plan = new QqPlan(scan, task, SystemClock.elapsedRealtime());
                return scan.summary().put("allFiles", Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager())
                    .put("expiresInSeconds", 300);
            }
            if (!name.equals("qq_review") || args.length() != 1 || !(args.opt("scanId") instanceof String))
                throw new IOException("请只提供本任务扫描返回的 scanId");
            Ticket ticket = current;
            if (ticket == null || ticket.plan == null) throw new IOException("请先在当前任务扫描 QQ");
            QqPlan plan = ticket.plan;
            plan.claim(task, args.getString("scanId"), SystemClock.elapsedRealtime());
            try {
                BooleanSupplier stop = () -> cancel.get() || closed || ticket != current
                    || SystemClock.elapsedRealtime() >= plan.expires;
                Decision decision = review(plan.scan, stop);
                if (stop.getAsBoolean() || decision == null)
                    return new JSONObject().put("ok", false).put("denied", true).put("confirmed", false)
                        .put("notice", "已取消、清单超时或离开前台。没有处理文件，请勿自动重新申请。");
                if (decision.chosen.isEmpty())
                    return new JSONObject().put("ok", true).put("confirmed", false).put("notice", "仅查看清单，未处理文件");
                return plan.apply(decision.chosen, decision.delete, () -> stop.getAsBoolean() || !unlocked());
            } finally { revoke(task); }
        } finally { busy.set(false); }
    }

    private Decision review(QqScan scan, BooleanSupplier stop) throws Exception {
        CompletableFuture<Decision> choice = new CompletableFuture<>();
        AlertDialog[] dialogs = new AlertDialog[2]; // only touched on the UI thread
        activity.runOnUiThread(() -> {
            if (choice.isDone() || stop.getAsBoolean() || !unlocked() || !activity.hasWindowFocus()) {
                choice.complete(null);
                return;
            }
            try { show(scan, choice, dialogs); }
            catch (RuntimeException unavailable) { choice.complete(null); }
        });
        try {
            while (!stop.getAsBoolean() && unlocked()) {
                try { return choice.get(250, TimeUnit.MILLISECONDS); }
                catch (TimeoutException pending) { /* cancellation and expiry */ }
            }
            return null;
        } finally {
            choice.complete(null);
            activity.runOnUiThread(() -> {
                for (AlertDialog dialog : dialogs) if (dialog != null && dialog.isShowing()) dialog.dismiss();
            });
        }
    }

    private String size(long bytes) { return Formatter.formatFileSize(activity, bytes); }
    private int dp(int n) { return Math.round(n * activity.getResources().getDisplayMetrics().density); }
    private void protect(AlertDialog d) {
        d.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        d.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        d.setCanceledOnTouchOutside(false);
        d.show();
    }
    private void show(QqScan scan, CompletableFuture<Decision> choice, AlertDialog[] dialogs) {
        int count = scan.candidates.size();
        String[] labels = new String[count];
        for (int i = 0; i < count; i++) {
            QqScan.Entry f = scan.candidates.get(i);
            labels[i] = size(f.size) + "　" + f.relative + (f.keeper == null
                ? "\n单份临时缓存，只能移走" : "\n相同副本保留在 " + f.keeper.relative);
        }
        BitSet selected = new BitSet();
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(18), dp(8), dp(18), 0);
        TextView notice = new TextView(activity);
        notice.setText(count == 0 ? "在可读取的 QQ 目录中，没有可安全处理的缓存。聊天、原图和收件始终保留。"
            : "只能处理超过一天的缓存，聊天、原图和收件始终保留。请先停止 QQ 写入。默认移到原目录的待清理子目录，可移回，不释放空间。");
        body.addView(notice);
        if (!scan.examples.isEmpty()) {
            Button examples = new Button(activity);
            examples.setText("查看重复文件样例（仅统计）");
            examples.setOnClickListener(v -> {
                StringBuilder text = new StringBuilder("按相同内容的额外字节排序，最多展示前 120 组，每组最多 3 条路径。重复不代表可删除。\n");
                for (QqScan.Duplicate group : scan.examples)
                    text.append('\n').append(group.copies).append(" 份，多占 ").append(size(group.bytes))
                        .append(group.sample).append('\n');
                dialogs[1] = new AlertDialog.Builder(activity).setTitle("完全相同的文件").setMessage(text)
                    .setPositiveButton("返回清单", null).create();
                protect(dialogs[1]);
            });
            body.addView(examples);
        }
        CheckBox permanent = new CheckBox(activity);
        permanent.setText("永久删除所选重复缓存，无法恢复");
        Button toggle = new Button(activity);
        ListView list = new ListView(activity);
        TextView total = new TextView(activity);
        if (count > 0) {
            body.addView(permanent);
            body.addView(toggle);
            body.addView(total);
            list.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
            list.setAdapter(new ArrayAdapter<String>(activity, android.R.layout.simple_list_item_multiple_choice, labels) {
                @Override public View getView(int pos, View convert, ViewGroup parent) {
                    CheckedTextView row = (CheckedTextView)super.getView(pos, convert, parent);
                    row.setSingleLine(false);
                    row.setMaxLines(Integer.MAX_VALUE);
                    row.setTextSize(13);
                    row.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    return row;
                }
            });
            body.addView(list, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                Math.min(dp(300), activity.getResources().getDisplayMetrics().heightPixels / 3)));
        }
        ScrollView viewport = new ScrollView(activity);
        viewport.addView(body);
        dialogs[0] = new AlertDialog.Builder(activity).setTitle("QQ 缓存核对 · " + count + " 项")
            .setView(viewport).setNegativeButton("取消", null).setPositiveButton(count > 0 ? "确认移走" : "完成", null)
            .setOnDismissListener(d -> choice.complete(null)).create();
        AlertDialog dialog = dialogs[0];
        protect(dialog);
        Button confirm = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        confirm.setOnClickListener(v -> {
            if (!dialog.getWindow().getDecorView().hasWindowFocus() || !unlocked() || choice.isDone()) return;
            if (count > 0 && selected.isEmpty()) return;
            choice.complete(new Decision(selected, permanent.isChecked()));
            dialog.dismiss();
        });
        if (count == 0) return;
        Runnable refresh = () -> {
            long bytes = 0;
            boolean anySingle = false;
            for (int i = selected.nextSetBit(0); i >= 0; i = selected.nextSetBit(i + 1)) {
                QqScan.Entry item = scan.candidates.get(i);
                bytes += item.size;
                if (item.keeper == null) anySingle = true;
            }
            toggle.setText(selected.isEmpty() ? "勾选全部重复缓存" : "清空所选");
            total.setText("已选 " + selected.cardinality() + " 项 · " + size(bytes)
                + (permanent.isChecked() && anySingle ? "　请取消单份缓存" : ""));
            confirm.setEnabled(!selected.isEmpty() && (!permanent.isChecked() || !anySingle));
            confirm.setText(permanent.isChecked() ? "确认永久删除" : "确认移走");
        };
        permanent.setOnCheckedChangeListener((v, enabled) -> refresh.run());
        toggle.setOnClickListener(v -> {
            boolean allCopies = selected.isEmpty();
            selected.clear();
            list.clearChoices();
            if (allCopies) for (int i = 0; i < count; i++) if (scan.candidates.get(i).keeper != null) {
                selected.set(i);
                list.setItemChecked(i, true);
            }
            list.requestLayout();
            refresh.run();
        });
        list.setOnItemClickListener((v, item, pos, id) -> {
            selected.set(pos, list.isItemChecked(pos));
            refresh.run();
        });
        refresh.run();
    }
}

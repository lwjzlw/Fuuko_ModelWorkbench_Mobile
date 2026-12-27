package io.github.fuuko.mwlocal;

import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.view.Display;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Short-lived view of a single foreground application window. Never save node handles across calls. */
@SuppressWarnings("deprecation")
final class ScreenWindow implements AutoCloseable {
    private final ScreenTask task;
    private final Rect area = new Rect();
    private final List<Item> all = new ArrayList<>(), visible = new ArrayList<>();
    private final JSONArray nodes = new JSONArray();
    private boolean heading, cache, size, chat, incomplete;
    private int remaining = 480;
    int id;
    String signature;

    private static String text(CharSequence s) {
        if (s == null) return "";
        if (s.length() > 4096) throw new IllegalStateException("控件文字过长，请先切换页面");
        return s.toString().trim();
    }

    private static String brief(String s) {
        return s.length() > 160 ? s.substring(0, 159) + "…" : s;
    }

    private static final class Item {
        final AccessibilityNodeInfo node;
        final Item parent;
        final Rect box = new Rect();
        String label, desc, resource, role;
        boolean blocked, risky, named, labelled, unknown, navigation, avatar;
        Item button;

        Item(AccessibilityNodeInfo node, Item parent) {
            this.node = node;
            this.parent = parent;
        }
        boolean editable() {
            return !blocked && node.isEditable() && node.isEnabled();
        }
        boolean shown() {
            return label != null && !box.isEmpty();
        }
        boolean scrollable() {
            return node.isScrollable() && node.isEnabled() && !risky;
        }
    }

    private ScreenWindow(ScreenTask task) { this.task = task; }

    static ScreenWindow read(ScreenTask task) throws Exception {
        ScreenWindow view = new ScreenWindow(task);
        try {
            view.scan();
            return view;
        } catch (Exception e) {
            view.close();
            throw e;
        }
    }

    private void scan() throws Exception {
        task.check();
        if (Build.VERSION.SDK_INT >= 33) task.host.clearCache();
        AccessibilityNodeInfo root = task.host.getRootInActiveWindow();
        if (root == null) throw new IllegalStateException("目标窗口不可读，请稍后 inspect");
        Item first = new Item(root, null);
        all.add(first);
        id = root.getWindowId();
        if (!task.pkg.contentEquals(text(root.getPackageName())))
            throw new IllegalStateException("当前应用与授权目标不同，请先 launch 或切回目标应用");
        if (task.sensitive(id)) throw new IllegalStateException("拒绝读取敏感窗口，请用户自行操作");
        AccessibilityWindowInfo window = root.getWindow();
        if (window == null) throw new IllegalStateException("未取得窗口信息，请稍后 inspect");
        try {
            if (!window.isActive() || !window.isFocused()
                    || window.getType() != AccessibilityWindowInfo.TYPE_APPLICATION
                    || (Build.VERSION.SDK_INT >= 30 && window.getDisplayId() != Display.DEFAULT_DISPLAY))
                throw new IllegalStateException("仅允许当前主屏幕前台应用，请关闭弹窗后重试");
            window.getBoundsInScreen(area);
            if (area.isEmpty()) throw new IllegalStateException("无有效窗口范围");
        } finally { window.recycle(); }
        visit(first, 0);
        task.requireWindow(id);
        for (Item item : all) {
            if (!item.shown()) continue;
            if (task.qq) {
                if (!item.navigation && !(storagePage() && ScreenPolicy.qqStorageLabel(item.label))) continue;
            } else if (!item.labelled && !item.editable() && !item.scrollable()) continue;
            for (Item p = item; p != null; p = p.parent) {
                if (!p.shown() || !p.node.isClickable()) continue;
                if (p.node.isEnabled() && p.named && !p.blocked && !p.risky
                        && (!task.qq || (item.navigation && !p.unknown))) item.button = p;
                break;
            }
            if (visible.size() == 96) { incomplete = true; break; }
            JSONObject row = new JSONObject().put("index", visible.size())
                .put("role", task.qq ? "View" : brief(item.role)).put("bounds", bounds(item.box))
                .put("clickable", item.button != null).put("editable", !task.qq && item.editable())
                .put("scrollable", item.scrollable());
            if (!item.label.isEmpty() && (!task.qq || ScreenPolicy.qqNavigation(item.label)
                    || (storagePage() && ScreenPolicy.qqStorageLabel(item.label))))
                row.put("text", brief(item.label));
            if (!item.desc.isEmpty() && (!task.qq || ScreenPolicy.qqNavigation(item.desc)))
                row.put("desc", brief(item.desc));
            if (item.avatar) row.put("desc", "顶部头像");
            if (!task.qq && !item.resource.isEmpty()) row.put("viewId", brief(item.resource));
            nodes.put(row);
            visible.add(item);
        }
        signature = id + "/" + area.toShortString() + "/" + nodes.toString();
    }

    private void visit(Item item, int depth) throws Exception {
        if (depth > 40 || --remaining < 0) throw new IllegalStateException("界面层级过深，请缩小当前页面");
        if (remaining % 16 == 0) task.check();
        AccessibilityNodeInfo node = item.node;
        if (node.getWindowId() != id || !task.pkg.equals(text(node.getPackageName())))
            throw new IllegalStateException("窗口包含其他应用内容，已中止读取");
        if (node.isPassword()) throw new IllegalStateException("检测到密码框，已阻止读取和操作");
        if (node.isVisibleToUser()) {
            node.getBoundsInScreen(item.box);
            if (!item.box.intersect(area)) item.box.setEmpty();
            item.label = text(node.getText());
            item.desc = text(node.getContentDescription());
            item.resource = text(node.getViewIdResourceName());
            String cls = text(node.getClassName());
            item.role = cls.substring(cls.lastIndexOf('.') + 1);
            String hint = text(node.getHintText());
            String fields = item.label + "\n" + item.desc + "\n" + hint + "\n" + item.resource;
            if (ScreenPolicy.secret(fields)) throw new IllegalStateException("检测到凭据或验证页面，已停止读取");
            item.labelled = item.named = !item.label.isEmpty() || !item.desc.isEmpty() || !hint.isEmpty();
            item.risky = item.blocked = (item.parent != null && item.parent.risky)
                || ScreenPolicy.unsafe(fields) || ScreenPolicy.unsafe(item.label)
                || ScreenPolicy.unsafe(item.desc) || ScreenPolicy.unsafe(hint);
            if (task.qq) {
                heading |= item.box.top < area.top + area.height() / 4
                    && (ScreenPolicy.qqHeading(item.label) || ScreenPolicy.qqHeading(item.desc));
                size |= ScreenPolicy.qqMetric(item.label) || ScreenPolicy.qqMetric(item.desc);
                cache |= item.label.matches("缓存(数据)?|清理缓存|清空缓存")
                    || (item.label.startsWith("缓存") && ScreenPolicy.qqMetric(item.label));
                chat |= node.isEditable() || ScreenPolicy.qqChat(fields);
                // QQ's home toolbar can expose just "头像". Never match contact avatars in the list.
                item.avatar = item.box.centerX() - area.left < area.width() / 5
                    && item.box.centerY() - area.top < area.height() / 8
                    && ("头像".equals(item.label) || "头像".equals(item.desc));
                item.navigation = item.avatar || ScreenPolicy.qqNavigation(item.label) || ScreenPolicy.qqNavigation(item.desc);
                item.unknown = (!item.label.isEmpty() && !ScreenPolicy.qqNavigation(item.label)
                        && !(item.avatar && "头像".equals(item.label)))
                    || (!item.desc.isEmpty() && !ScreenPolicy.qqNavigation(item.desc)
                        && !(item.avatar && "头像".equals(item.desc)))
                    || !hint.isEmpty() || item.resource.matches("(?i).*(chat|contact|conversation|message|session|buddy).*");
            }
        }
        int count = node.getChildCount();
        if (count > remaining) throw new IllegalStateException("当前页面控件过多，暂不能安全操作");
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) throw new IllegalStateException("页面正在变化，请重新 inspect");
            Item next = new Item(child, item);
            all.add(next);
            visit(next, depth + 1);
            item.blocked |= next.blocked;
            item.named |= next.named;
            item.unknown |= next.unknown;
        }
    }

    private JSONArray bounds(Rect box) throws Exception {
        return new JSONArray().put(percent(box.left - area.left, area.width()))
            .put(percent(box.top - area.top, area.height()))
            .put(percent(box.right - area.left, area.width()))
            .put(percent(box.bottom - area.top, area.height()));
    }
    private double percent(int distance, int total) {
        return Math.round(distance * 1000d / total) / 10d;
    }
    boolean storagePage() { return heading && cache && size && !chat; }
    JSONObject describe(JSONObject out) throws Exception {
        return out.put("window", id).put("width", area.width()).put("height", area.height())
            .put("boundsUnit", "window_percent").put("nodes", nodes).put("truncated", incomplete);
    }

    private Item at(int index) {
        if (index < 0 || index >= visible.size()) throw new IllegalArgumentException("该索引不可用，请重新 inspect");
        return visible.get(index);
    }

    private int x(float p) { return area.left + Math.round(p * area.width() / 100); }
    private int y(float p) { return area.top + Math.round(p * area.height() / 100); }

    // A tap always resolves to a safe UI node, never to a blind touch on another window.
    private Item buttonAt(float[] p) {
        int x = x(p[0]), y = y(p[1]);
        Item nearest = null;
        for (Item item : visible) {
            if (item.button == null || !item.box.contains(x, y)) continue;
            if (nearest == null || nearest.box.contains(item.button.box)) nearest = item.button;
            else if (!item.button.box.contains(nearest.box)) return null;
        }
        return nearest;
    }

    void perform(ScreenPolicy.Command command) throws Exception {
        task.requireWindow(id);
        boolean accepted;
        switch (command.action) {
            case "click": case "tap": {
                Item button = command.points == null ? at(command.index).button : buttonAt(command.points);
                if (button == null) throw new IllegalArgumentException("没有可安全点按的控件，请 inspect 后选择 clickable 节点");
                accepted = button.node.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                break;
            }
            case "input": {
                Item entry = at(command.index);
                if (task.qq || !entry.editable()) throw new IllegalArgumentException("当前不是可输入的普通文本框");
                Bundle data = new Bundle();
                data.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, command.text);
                accepted = entry.node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, data);
                break;
            }
            case "swipe": {
                float[] p = command.points;
                int startX = x(p[0]), startY = y(p[1]);
                int endX = x(p[2]), endY = y(p[3]);
                Item panel = null;
                for (Item item : all) if (item.shown() && item.scrollable() && item.box.contains(startX, startY)
                        && (panel == null || panel.box.contains(item.box))) panel = item;
                if (panel == null) throw new IllegalArgumentException("请在可滚动区域内滑动");
                // Scroll that exact target. Display-coordinate gestures could swipe a row
                // to delete it, or land in a different app when the foreground changes.
                if (task.qq || Math.abs(endY - startY) >= Math.abs(endX - startX)) {
                    accepted = panel.node.performAction(endY < startY ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                        : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
                } else accepted = panel.node.performAction((endX < startX
                    ? AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT
                    : AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT).getId());
                break;
            }
            default: throw new IllegalArgumentException("不支持的界面操作");
        }
        if (!accepted) throw new IllegalStateException("目标应用未接受操作，请检查当前界面");
    }

    @Override public void close() {
        for (Item item : all) item.node.recycle();
        all.clear();
    }
}

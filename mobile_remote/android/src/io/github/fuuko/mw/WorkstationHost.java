package io.github.fuuko.mw;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.InputType;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.Toast;

/** The Mobile UI alone may initiate enrollment. Nothing from an intent or a web page chooses the host. */
public final class WorkstationHost {
    private static final String KEY = "bound_https_host_v1";
    private static volatile String host;
    private static boolean failed;
    private WorkstationHost() {}

    static synchronized boolean load(Context context) {
        if (failed) return false;
        String saved = Alerts.prefs(context).getString(KEY, "");
        String checked = HostPolicy.normalize(saved);
        if (checked == null || !checked.equals(saved) || (host != null && !host.equals(checked))) return false;
        host = checked;
        return true;
    }

    static boolean accepts(String url) { return HostPolicy.accepts(host, url); }
    static String origin() {
        String domain = host;
        if (domain == null) throw new IllegalStateException("未绑定 Workstation");
        return "https://" + domain;
    }
    static String base() { return origin() + "/mw/"; }

    /** The bundled phone workspace can use only the previously confirmed HTTPS origin. */
    public static String sessionBase(Context context) throws java.io.IOException {
        if (!load(context)) throw new java.io.IOException("请先连接自己的 Workstation 站点");
        return base();
    }

    private static synchronized boolean bind(Activity activity, String domain) {
        SharedPreferences prefs = Alerts.prefs(activity);
        if (failed || host != null || prefs.contains(KEY) || !prefs.getString("token", "").isEmpty()
                || !domain.equals(HostPolicy.normalize(domain))) return false;
        // A failed commit can still change the in-memory preferences. Fail closed for this process.
        if (!prefs.edit().putString(KEY, domain).commit()) { failed = true; return false; }
        host = domain;
        return true;
    }

    static void setup(Activity activity, Runnable ready) {
        SharedPreferences prefs = Alerts.prefs(activity);
        if (prefs.contains(KEY) || !prefs.getString("token", "").isEmpty()) {
            Toast.makeText(activity, "已有绑定记录或配对信息，无法更换站点。", Toast.LENGTH_LONG).show();
            return;
        }
        EditText input = new EditText(activity);
        input.setSingleLine();
        input.setSaveEnabled(false);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        input.setImeOptions(EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING);
        input.setHint("只填 HTTPS 域名");
        AlertDialog setup = new AlertDialog.Builder(activity).setTitle("连接 Workstation")
                .setMessage("需要自己部署的 MW 网关。请输入你信任的域名，服务路径固定为 /mw/，端口为 443。使用 Mobile 无需连接。")
                .setView(input).setNegativeButton("取消", null).setPositiveButton("核对地址", null).show();
        setup.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
        setup.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String name = HostPolicy.normalize(input.getText().toString().trim());
            if (name == null) {
                input.setError("请填写完整的英文字母域名，不含协议、路径、端口或账号");
                return;
            }
            setup.dismiss();
            AlertDialog confirm = new AlertDialog.Builder(activity).setTitle("确认绑定这个站点？")
                    .setMessage("https://" + name + "/mw/\n\n该站点提供电脑工作区网页，配对后会接收连接口令和电脑端对话。手动迁移时，在线会话包也经过该站点。可选暂存服务只保存加密包。请核实域名和站点所有者。绑定后不能改址，清除应用数据会丢失本机记录。")
                    .setNegativeButton("取消", null).setPositiveButton("绑定并连接", null).show();
            confirm.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).setFilterTouchesWhenObscured(true);
            confirm.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
                if (activity.isFinishing() || activity.isDestroyed() || !button.hasWindowFocus()) return;
                confirm.dismiss();
                if (bind(activity, name)) ready.run();
                else Toast.makeText(activity, "未能保存绑定。请检查存储或已有配对。", Toast.LENGTH_LONG).show();
            });
        });
    }
}

package io.github.fuuko.mwlocal;

import org.json.JSONObject;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

/** Pure validation shared by every task action. Never accept a new target from a model call. */
final class ScreenPolicy {
    static final long MAX_MILLIS = 15 * 60_000L;

    static boolean isQQ(String pkg) {
        return "com.tencent.mobileqq".equals(pkg) || "com.tencent.tim".equals(pkg)
            || "com.tencent.qqlite".equals(pkg) || "com.tencent.mobileqqi".equals(pkg);
    }

    static boolean target(String pkg, String self) {
        return pkg != null && pkg.length() <= 180 && !pkg.equals(self)
            && pkg.matches("[a-zA-Z][a-zA-Z0-9_]*(?:\\.[a-zA-Z][a-zA-Z0-9_]*)+")
            && PhoneControl.allowed(pkg, "App", true, false)
            && !pkg.matches("(?i).*(shizuku|superuser|magisk|keystore|accessibility|safecenter|deviceadmin|permissioncontroller|authenticator|keychain|devicepolicy|dialer).*")
            && !pkg.matches("(?i)(android\\..*|com\\.android\\.(phone|server|documentsui|providers|shell|telecom)(\\..*)?)");
    }

    static boolean grant(String id, String pkg, String self, long now, long end) {
        return id != null && !id.trim().isEmpty() && id.length() <= 256
            && target(pkg, self) && end > now && end - now <= MAX_MILLIS;
    }

    private static final Pattern SPACE = Pattern.compile("[\\s\\p{Cf}_-]");
    private static String fold(String value) {
        return SPACE.matcher(Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT))
            .replaceAll("");
    }

    // A sensitive page blocks the whole observation. A destructive button on a normal
    // page blocks that control and its ancestors even when addressed by coordinates.
    private static final Pattern SECRET = Pattern.compile(
        "password|passcode|otpcode|one.time.code|verificationcode|credential|keyguard|biometric|"
        + "输入密码|输入验证码|短信验证码|支付密码|身份验证|验证身份|扫码登录|银行卡号|验证码登录|安全验证|交易密码|口令登录|密码登录|授权登录|登录密码|输入手机号");
    private static final Pattern ACTIVITY = Pattern.compile(
        "login|signin|passw|credential|payment|wallet|transfermoney|biometric|lockscreen|authenticat|"
        + "authorize|oauth|permission|accountmanager|safeverify|keyguard|registeractivity|settingsecurity");
    private static final Pattern UNSAFE = Pattern.compile(
        "授权|允许|同意|登录|登入|退出|登出|注册|注销|验证|密码|账号|帐号|账户|更换绑定|绑定手机|解绑|权限|"
        + "删除|清除|清空|清理|移除|卸载|重置|恢复出厂|销毁|丢弃|格式化|"
        + "发送|转发|发布|分享|上传|提交|确认|确定|购买|下单|支付|付款|转账|红包|充值|扫码|收款|钱包|"
        + "allow|permit|grant|consent|accept|auth|login|signin|logout|account|password|passkey|install|"
        + "erase|delete|remove|discard|wipe|reset|clear|clean|send|forward|publish|share|upload|submit|"
        + "confirm|payment|paynow|checkout|purchase|transfer|buynow");
    static boolean secret(String text) { return SECRET.matcher(fold(text)).find(); }
    static boolean sensitiveActivity(String cls) { return ACTIVITY.matcher(fold(cls)).find(); }
    static boolean unsafe(String text) {
        String key = fold(text);
        return UNSAFE.matcher(key).find() || key.equals("ok") || key.equals("yes")
            || key.equals("pay") || key.equals("buy") || key.equals("agree");
    }

    static boolean qqNavigation(String label) {
        switch (fold(label).replaceFirst("[,、]按钮$", "")) {
            case "我的头像": case "个人头像": case "个人中心": case "打开侧边栏": case "侧边栏":
            case "我的": case "我": case "设置": case "通用": case "返回":
            case "存储管理": case "存储空间": case "空间管理": case "存储空间管理": case "空间占用":
            case "storage": case "settings": case "general": case "back": return true;
            default: return false;
        }
    }

    private static final Pattern HEADING = Pattern.compile("存储空间(管理)?|空间管理|存储管理|空间占用|storage");
    private static final Pattern METRIC = Pattern.compile(
        "(qq)?(缓存(数据)?|聊天记录|占用空间|文件|图片|视频|已用|已使用|可用|剩余|总计|系统|其他)?[:：]?\\d+(\\.\\d+)?([kmgt]i?b|b|%)");
    private static final Pattern CHAT = Pattern.compile(
        "发送|转发|群聊|进入聊天|联系人|未读|聊天设置|好友|语音通话|动态|聊天输入|撤回|置顶|消息|个人资料");
    static boolean qqHeading(String label) { return HEADING.matcher(fold(label)).matches(); }
    static boolean qqMetric(String label) { return METRIC.matcher(fold(label)).matches(); }
    static boolean qqChat(String label) { return CHAT.matcher(fold(label)).find(); }
    static boolean qqStorageLabel(String label) {
        return qqMetric(label) || fold(label).matches("缓存(数据)?|聊天记录|文件|图片|视频|占用空间|系统|其他|已用|可用|总计");
    }
    static boolean snapshotAllowed(boolean granted, boolean qq, boolean storagePage, int apiLevel) {
        return granted && (!qq || storagePage) && apiLevel >= 34;
    }

    static final class Command {
        final String action, text;
        final int index;
        final float[] points;

        Command(JSONObject args, boolean qq) {
            action = args.optString("action", "");
            text = args.opt("text") instanceof String ? args.optString("text") : "";
            Object i = args.opt("index");
            index = i instanceof Number ? ((Number)i).intValue() : -1;
            points = action.equals("tap") || action.equals("swipe")
                ? new PhoneControl.Action(action, args).points : null;
            switch (action) {
                case "launch": case "inspect": case "screenshot": case "back": case "return_mw":
                    if (args.length() == 1) return;
                    break;
                case "input":
                    if (qq) throw new IllegalArgumentException("QQ 任务只浏览存储信息，不能输入文字");
                    if (text.isEmpty() || text.length() > 512 || text.matches("(?s).*[\\p{Cc}\\p{Cf}].*"))
                        throw new IllegalArgumentException("仅支持单行普通文字，最多 512 字符");
                    // fall through
                case "click":
                    if (args.length() == (action.equals("click") ? 2 : 3)
                            && index >= 0 && index < 96 && ((Number)i).doubleValue() == index) return;
                    break;
                case "tap": return;
                case "swipe":
                    if (Math.hypot(points[2] - points[0], points[3] - points[1]) < 5)
                        throw new IllegalArgumentException("滑动距离过短");
                    if (qq && Math.abs(points[3] - points[1]) <= Math.abs(points[2] - points[0]))
                        throw new IllegalArgumentException("QQ 任务仅允许纵向滚动");
                    return;
                default: break;
            }
            throw new IllegalArgumentException("手机任务操作或参数无效，请使用指定动作和必需参数");
        }
    }
}

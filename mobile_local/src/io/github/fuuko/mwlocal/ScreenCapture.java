package io.github.fuuko.mwlocal;

import android.accessibilityservice.AccessibilityService;
import android.graphics.Bitmap;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CompletableFuture;

/** API 34+ only. Never fall back to a display-wide capture or persist the image. */
final class ScreenCapture {
    static String read(ScreenTask task, int window) throws Exception {
        CompletableFuture<AccessibilityService.ScreenshotResult> result = new CompletableFuture<>();
        task.requireWindow(window);
        task.host.takeScreenshotOfWindow(window, Runnable::run, new AccessibilityService.TakeScreenshotCallback() {
            @Override public void onSuccess(AccessibilityService.ScreenshotResult value) { result.complete(value); }
            @Override public void onFailure(int error) {
                result.completeExceptionally(new IllegalStateException("系统未允许目标窗口截图，错误码 " + error));
            }
        });
        try {
            AccessibilityService.ScreenshotResult shot = task.await(result);
            task.requireWindow(window);
            Bitmap raw = Bitmap.wrapHardwareBuffer(shot.getHardwareBuffer(), shot.getColorSpace());
            if (raw == null) throw new IllegalStateException("无法读取窗口图像");
            try {
                if ((long)raw.getWidth() * raw.getHeight() > 16_000_000)
                    throw new IllegalStateException("窗口图像过大");
                float ratio = Math.min(1f, 1440f / Math.max(raw.getWidth(), raw.getHeight()));
                Bitmap small = Bitmap.createScaledBitmap(raw, Math.max(1, Math.round(raw.getWidth() * ratio)),
                    Math.max(1, Math.round(raw.getHeight() * ratio)), true);
                try {
                    Bitmap copy = small.copy(Bitmap.Config.ARGB_8888, false);
                    if (copy == null) throw new IllegalStateException("无法转换窗口图像");
                    try {
                        ByteArrayOutputStream data = new ByteArrayOutputStream();
                        if (!copy.compress(Bitmap.CompressFormat.JPEG, 82, data) || data.size() > 768 * 1024)
                            throw new IllegalStateException("窗口图像无法压缩到请求大小限制内");
                        return "data:image/jpeg;base64," + Base64.encodeToString(data.toByteArray(), Base64.NO_WRAP);
                    } finally { copy.recycle(); }
                } finally { if (small != raw) small.recycle(); }
            } finally { raw.recycle(); }
        } finally {
            // A cancelled task may still receive a late framework callback.
            result.thenAccept(shot -> shot.getHardwareBuffer().close());
        }
    }
}

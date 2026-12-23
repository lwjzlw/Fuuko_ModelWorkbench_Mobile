package io.github.fuuko.mw;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.net.Uri;
import android.widget.Toast;

/** Public builds use the release page only. Workstation cannot supply an app installer. */
final class UpdateController {
    private final Activity activity;
    private static final String RELEASES = "https://github.com/lwjzlw/Fuuko_ModelWorkbench_Mobile/releases/latest";

    UpdateController(Activity activity) { this.activity = activity; }

    void requestUpdate() {
        try {
            activity.startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES))
                    .addCategory(Intent.CATEGORY_BROWSABLE));
        } catch (ActivityNotFoundException ignored) {
            Toast.makeText(activity, "请在浏览器打开 " + RELEASES, Toast.LENGTH_LONG).show();
        }
    }
}

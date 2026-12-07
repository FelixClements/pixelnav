package app.pixelnav;

import android.app.ActivityOptions;
import android.app.Application;
import android.content.Context;
import android.os.Bundle;
import android.util.Log;

import java.lang.reflect.Method;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

public class App extends Application {
    @Override
    protected void attachBaseContext(Context base) {
        super.attachBaseContext(base);
        HiddenApiBypass.addHiddenApiExemptions("");
    }

    /**
     * Task-level custom animation (hidden API), used when opening PixelRecents or quick-switching
     * so ColorOS doesn't play its default task shrink animation.
     */
    static Bundle taskAnim(Context c, int enter, int exit) {
        try {
            for (Method m : ActivityOptions.class.getMethods()) {
                if (m.getName().equals("makeCustomTaskAnimation") && m.getParameterCount() == 6) {
                    ActivityOptions o = (ActivityOptions) m.invoke(null, c, enter, exit, null, null, null);
                    return o.toBundle();
                }
            }
        } catch (Throwable t) {
            Log.w(Shell.TAG, "makeCustomTaskAnimation unavailable", t);
        }
        return ActivityOptions.makeCustomAnimation(c, enter, exit).toBundle();
    }
}

package app.deskdiary.android;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(intent.getAction())) {
            OfficeAlarm.schedule(context);
            OfficeJob.kick(context, true);
            OfficeRecorder.restore(context);
            Log.i(DashboardActivity.TAG, "Opening dashboard after boot");
            context.startActivity(new Intent(context, DashboardActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        }
    }
}

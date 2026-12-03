package app.deskdiary.android;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobScheduler;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

import java.time.Instant;
import java.time.ZoneId;

public final class OfficeAlarm extends BroadcastReceiver {
    private static final String DAILY = "app.deskdiary.android.OFFICE_DAILY";
    private static final String RETRY = "app.deskdiary.android.OFFICE_RETRY";

    static void schedule(Context context) {
        JobScheduler old = context.getSystemService(JobScheduler.class);
        old.cancel(7901);
        old.cancel(7902);
        long next = OfficeSchedule.nextWake(Instant.now(), ZoneId.systemDefault()).toEpochMilli();
        context.getSystemService(AlarmManager.class).setExactAndAllowWhileIdle(
                AlarmManager.RTC_WAKEUP, next, alarm(context, DAILY, 7901));
    }

    static void retry(Context context, long elapsedAt) {
        context.getSystemService(AlarmManager.class).setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP, elapsedAt, alarm(context, RETRY, 7902));
    }

    static void clearRetry(Context context) {
        context.getSystemService(AlarmManager.class).cancel(alarm(context, RETRY, 7902));
    }

    private static PendingIntent alarm(Context context, String action, int id) {
        return PendingIntent.getBroadcast(context, id,
                new Intent(context, OfficeAlarm.class).setAction(action), PendingIntent.FLAG_IMMUTABLE);
    }

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (DAILY.equals(action)) Log.i(DashboardActivity.TAG, "Office daily alarm received");
        if (!RETRY.equals(action)) schedule(context);
        OfficeJob.kick(context, true);
    }
}

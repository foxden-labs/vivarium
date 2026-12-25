package io.github.foxdenlabs.vivarium;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import androidx.core.app.NotificationCompat;
import androidx.core.app.ServiceCompat;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.drawable.IconCompat;

/*
 * Lets the open tool finish what it is doing after you leave the app.
 *
 * Android freezes an app a few seconds after it goes out of sight, which cuts
 * a long download or an upload in half. While this service runs it
 * doesn't. It does no work of its own: the tool keeps running in the same
 * WebView as before, and this only holds the door open.
 *
 * It shows a quiet notification with a Stop button. Android 12 and up wait
 * about ten seconds before showing it, so short work never flashes one. It
 * ends when the tool says so, when the tool closes, on Stop, or after
 * LIMIT, whichever comes first.
 */
public class HoldService extends Service {

    private static final String CHANNEL = "hold";
    private static final String STOP = "stop";
    private static final int NID = 71;
    private static final long LIMIT = 20 * 60_000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static HoldService live;
    // The tool being held for. Null means nobody needs it, even if Android is still starting the service.
    private static volatile String wanted;

    private PowerManager.WakeLock lock;
    private final Runnable limit = () -> finish(true);

    /** Must be called while the app is on screen, or Android refuses. */
    static void begin(Context ctx, String id, String text) {
        wanted = id;
        Intent i = new Intent(ctx, HoldService.class).putExtra("id", id).putExtra("text", text);
        ContextCompat.startForegroundService(ctx, i);
    }

    static void end(String id) {
        if (id != null && !id.equals(wanted)) return;
        wanted = null;
        // Not up yet: onStartCommand sees that nobody wants it and leaves. Stopping it
        // before it has called startForeground would crash the app.
        MAIN.post(() -> { if (live != null && wanted == null) live.finish(false); });
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && STOP.equals(intent.getAction())) {
            if (live == null) stopSelf(); else finish(true);
            return START_NOT_STICKY;
        }
        String id = intent == null ? null : intent.getStringExtra("id");
        String text = intent == null ? null : intent.getStringExtra("text");
        try {
            ServiceCompat.startForeground(this, NID, note(id == null ? "" : id, text),
                Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC : 0);
        } catch (Exception e) {
            wanted = null;
            stopSelf();
            return START_NOT_STICKY;
        }
        live = this;
        if (wanted == null) { finish(false); return START_NOT_STICKY; }

        MAIN.removeCallbacks(limit);
        MAIN.postDelayed(limit, LIMIT);
        if (lock == null) {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "vivarium:hold");
            lock.setReferenceCounted(false);
        }
        lock.acquire(LIMIT);
        return START_NOT_STICKY;
    }

    /** tell: the tool didn't ask for this ending, so let it know. */
    private void finish(boolean tell) {
        String id = wanted;
        wanted = null;
        if (tell && id != null) VivariumPlugin.holdStopped(id);
        MAIN.removeCallbacks(limit);
        if (lock != null && lock.isHeld()) lock.release();
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
        if (live == this) live = null;
        stopSelf();
    }

    // Android 15 puts its own daily limit on this kind of service.
    @Override
    public void onTimeout(int startId, int fgsType) { finish(true); }

    // Swiped away from recents: the tool is gone with it.
    @Override
    public void onTaskRemoved(Intent rootIntent) { finish(false); }

    @Override
    public void onDestroy() {
        MAIN.removeCallbacks(limit);
        if (lock != null && lock.isHeld()) lock.release();
        if (live == this) live = null;
        super.onDestroy();
    }

    private Notification note(String id, String text) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Finishing up", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("While a tool finishes something after you leave");
            ch.setShowBadge(false);
            getSystemService(NotificationManager.class).createNotificationChannel(ch);
        }
        org.json.JSONObject meta = Notifier.toolMeta(this, id);
        int color = 0xfff97316;
        try { color = Color.parseColor(meta.optString("accent", "#f97316")); } catch (Exception ignored) {}

        Intent open = new Intent(Intent.ACTION_VIEW, Uri.parse("vivarium://tool/" + id));
        open.setClass(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        int f = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
        Intent stop = new Intent(this, HoldService.class).setAction(STOP);

        return new NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(IconCompat.createWithBitmap(Notifier.mark()))
            .setColor(color)
            .setContentTitle(meta.optString("name", "Vivarium"))
            .setContentText(text == null || text.isEmpty() ? "Finishing up" : text)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_DEFERRED)
            .setContentIntent(PendingIntent.getActivity(this, NID, open, f))
            .addAction(0, "Stop", PendingIntent.getService(this, NID, stop, f))
            .build();
    }
}

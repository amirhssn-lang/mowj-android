package app.mowj.player;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

/** Foreground service: keeps playback alive in the background and shows the media notification. */
public class PlayerService extends Service {
  static final int NID = 7;
  static final String CH = "mowj_playback";
  static final String A_PP = "app.mowj.player.PP", A_NEXT = "app.mowj.player.NEXT",
      A_PREV = "app.mowj.player.PREV", A_STOP = "app.mowj.player.STOP";
  public static volatile PlayerService svc;

  private boolean fg = false;
  private final Handler h = new Handler(Looper.getMainLooper());
  private final Runnable idle = new Runnable() {
    @Override public void run() {
      PlayerCore.get(PlayerService.this).release();
      stopForeground(true);
      fg = false;
      stopSelf();
    }
  };

  public static void start(Context c) {
    try {
      Intent i = new Intent(c, PlayerService.class);
      if (Build.VERSION.SDK_INT >= 26) c.startForegroundService(i); else c.startService(i);
    } catch (Exception e) { /* background start not allowed: ignore */ }
  }

  @Override public void onCreate() {
    super.onCreate();
    svc = this;
    if (Build.VERSION.SDK_INT >= 26) {
      NotificationChannel ch = new NotificationChannel(CH, "Playback", NotificationManager.IMPORTANCE_LOW);
      ch.setShowBadge(false);
      ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
      nm().createNotificationChannel(ch);
    }
  }

  @Override public int onStartCommand(Intent i, int flags, int startId) {
    PlayerCore core = PlayerCore.get(this);
    String a = i == null ? null : i.getAction();
    if (!fg) {
      Notification n = build(core);
      if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
      else startForeground(NID, n);
      fg = true;
    }
    if (A_PP.equals(a)) core.toggle();
    else if (A_NEXT.equals(a)) core.next(false);
    else if (A_PREV.equals(a)) core.prev();
    else if (A_STOP.equals(a)) {
      core.pause();
      core.release();
      stopForeground(true);
      fg = false;
      stopSelf();
      return START_NOT_STICKY;
    }
    refresh();
    return START_NOT_STICKY;
  }

  void refresh() {
    PlayerCore core = PlayerCore.get(this);
    boolean on = core.isPlaying() || core.wantsPlay();
    Notification n = build(core);
    h.removeCallbacks(idle);
    if (on) {
      if (!fg) {
        if (Build.VERSION.SDK_INT >= 29) startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        else startForeground(NID, n);
        fg = true;
      } else nm().notify(NID, n);
    } else {
      if (fg) { stopForeground(false); fg = false; }
      nm().notify(NID, n);
      h.postDelayed(idle, 5 * 60 * 1000L);
    }
  }

  private NotificationManager nm() { return (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE); }

  private int flags() { return PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0); }

  private PendingIntent act(String action, int rc) {
    Intent i = new Intent(this, PlayerService.class).setAction(action);
    if (Build.VERSION.SDK_INT >= 26) return PendingIntent.getForegroundService(this, rc, i, flags());
    return PendingIntent.getService(this, rc, i, flags());
  }

  private Notification build(PlayerCore core) {
    PlayerCore.Track t = core.current();
    Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CH) : new Notification.Builder(this);
    int small = getResources().getIdentifier("ic_stat_mowj", "drawable", getPackageName());
    if (small == 0) small = android.R.drawable.ic_media_play;
    b.setSmallIcon(small)
        .setContentTitle(t != null ? t.title : "Mowj")
        .setContentText(t != null ? t.artist : "")
        .setOnlyAlertOnce(true)
        .setShowWhen(false)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setCategory(Notification.CATEGORY_TRANSPORT)
        .setDeleteIntent(act(A_STOP, 3));
    Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
    if (launch != null) b.setContentIntent(PendingIntent.getActivity(this, 0, launch, flags()));
    Bitmap art = core.art();
    if (art != null) b.setLargeIcon(art);
    boolean pl = core.isPlaying();
    b.addAction(android.R.drawable.ic_media_previous, "Previous", act(A_PREV, 1));
    b.addAction(pl ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play, pl ? "Pause" : "Play", act(A_PP, 2));
    b.addAction(android.R.drawable.ic_media_next, "Next", act(A_NEXT, 4));
    b.setStyle(new Notification.MediaStyle().setMediaSession(core.token()).setShowActionsInCompactView(0, 1, 2));
    return b.build();
  }

  /** Swiping the app away while paused must not leave a service behind. */
  @Override public void onTaskRemoved(Intent rootIntent) {
    PlayerCore core = PlayerCore.get(this);
    if (!core.isPlaying() && !core.wantsPlay()) {
      core.release();
      stopForeground(true);
      fg = false;
      stopSelf();
    }
    super.onTaskRemoved(rootIntent);
  }

  @Override public void onDestroy() {
    h.removeCallbacks(idle);
    svc = null;
    super.onDestroy();
  }

  @Override public IBinder onBind(Intent intent) { return null; }
}

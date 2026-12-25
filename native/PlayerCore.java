package app.mowj.player;

import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Bitmap;
import android.database.ContentObserver;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.KeyEvent;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Native playback engine: queue, MediaPlayer, audio focus and the system MediaSession. */
public final class PlayerCore {
  public static final class Track {
    public long id, albumId, dur;
    public String title, artist, album, path;
  }

  public interface Listener { void onState(); }

  private static PlayerCore inst;

  public static synchronized PlayerCore get(Context c) {
    if (inst == null) inst = new PlayerCore(c.getApplicationContext());
    return inst;
  }

  public final Map<Long, Track> lib = new ConcurrentHashMap<>();
  public volatile Listener listener;

  private final Context ctx;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final ExecutorService artIo = Executors.newSingleThreadExecutor();
  private final AudioManager am;
  private final MediaSession session;
  private MediaPlayer mp;
  private boolean prepared = false, wantPlay = false, sessionOn = false;
  private final ArrayList<Long> base = new ArrayList<>();
  private final ArrayList<Long> q = new ArrayList<>();
  private int qi = -1, qv = 0, repeat = 0, errs = 0;
  private boolean shuffle = false, hasFocus = false, resumeOnFocus = false, errFlag = false;
  private final float vol = 1f; // player gain stays at 1.0 (only ducked temporarily); loudness = system media volume
  private long curId = -1, artFor = -1;
  private Bitmap curArt;
  private AudioFocusRequest focusReq;
  private int clicks = 0;
  private float lastVol = -1f;
  private volatile int libv = 0;
  private final Runnable clickRun = () -> {
    int n = clicks;
    clicks = 0;
    if (n == 1) toggle(); else if (n == 2) next(false); else if (n >= 3) prev();
  };

  private PlayerCore(Context c) {
    ctx = c;
    am = (AudioManager) c.getSystemService(Context.AUDIO_SERVICE);
    session = new MediaSession(c, "Mowj");
    session.setCallback(new MediaSession.Callback() {
      @Override public void onPlay() { resume(); }
      @Override public void onPause() { pause(); }
      @Override public void onStop() { pause(); }
      @Override public void onSkipToNext() { next(false); }
      @Override public void onSkipToPrevious() { prev(); }
      @Override public void onSeekTo(long p) { seek((int) p); }
      @Override public void onFastForward() { seek(pos() + 10000); }
      @Override public void onRewind() { seek(Math.max(0, pos() - 10000)); }
      @Override @SuppressWarnings("deprecation")
      public boolean onMediaButtonEvent(Intent i) {
        KeyEvent e = i == null ? null : (KeyEvent) i.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
        if (e == null) return false;
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() > 0) return true;
        switch (e.getKeyCode()) {
          case KeyEvent.KEYCODE_HEADSETHOOK:
          case KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE:
            clicks++;
            main.removeCallbacks(clickRun);
            main.postDelayed(clickRun, 380);
            return true;
          case KeyEvent.KEYCODE_MEDIA_PLAY: resume(); return true;
          case KeyEvent.KEYCODE_MEDIA_PAUSE:
          case KeyEvent.KEYCODE_MEDIA_STOP: pause(); return true;
          case KeyEvent.KEYCODE_MEDIA_NEXT: next(false); return true;
          case KeyEvent.KEYCODE_MEDIA_PREVIOUS: prev(); return true;
          case KeyEvent.KEYCODE_MEDIA_FAST_FORWARD: seek(pos() + 10000); return true;
          case KeyEvent.KEYCODE_MEDIA_REWIND: seek(Math.max(0, pos() - 10000)); return true;
          default: return false;
        }
      }
    }, main);
    try {
      c.getContentResolver().registerContentObserver(Settings.System.CONTENT_URI, true, new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) {
          float v = sysVolume();
          if (Math.abs(v - lastVol) > 1e-4f) { lastVol = v; emit(); }
        }
      });
    } catch (Exception e) { /* volume sync is best-effort */ }
    try {
      c.getContentResolver().registerContentObserver(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, new ContentObserver(main) {
        @Override public void onChange(boolean selfChange) { libv++; emit(); }
      });
    } catch (Exception e) { /* manual refresh still works */ }
    c.registerReceiver(new BroadcastReceiver() {
      @Override public void onReceive(Context context, Intent intent) {
        if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) pause();
      }
    }, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
  }

  public void run(Runnable r) {
    if (Looper.myLooper() == Looper.getMainLooper()) r.run(); else main.post(r);
  }

  /* ---------- commands (all hop to the main thread) ---------- */

  public void play(List<Long> ids, long start, boolean sh) {
    final ArrayList<Long> list = new ArrayList<>();
    for (Long id : ids) if (lib.containsKey(id)) list.add(id);
    if (list.isEmpty()) return;
    final long st = list.contains(start) ? start : list.get(0);
    final boolean s2 = sh;
    run(() -> {
      base.clear();
      base.addAll(list);
      shuffle = s2;
      rebuild(st);
      qv++;
      qi = q.indexOf(st);
      errs = 0;
      load(true);
    });
  }

  public void jump(final int i) {
    run(() -> { if (i >= 0 && i < q.size()) { qi = i; load(true); } });
  }

  public void toggle() {
    run(() -> { if (isPlaying() || (wantPlay && !prepared)) pauseImpl(); else resumeImpl(); });
  }

  public void resume() { run(this::resumeImpl); }

  public void pause() { run(this::pauseImpl); }

  public void next(final boolean auto) { run(() -> nextImpl(auto)); }

  public void prev() {
    run(() -> {
      if (pos() > 3000 || qi <= 0) seekImpl(0); else { qi--; load(true); }
    });
  }

  public void seek(final int ms) { run(() -> seekImpl(ms)); }

  public void setShuffle(final boolean on) {
    run(() -> {
      shuffle = on;
      if (curId >= 0 && !base.isEmpty()) { rebuild(curId); qi = q.indexOf(curId); qv++; }
      emit();
    });
  }

  public void setRepeat(final int m) { run(() -> { repeat = m; emit(); }); }

  /** Sets the system MEDIA volume, so the slider, hardware keys and headset keys all share one volume. */
  public void setSysVolume(final float v) {
    run(() -> {
      try {
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(max, Math.round(v * max))), 0);
      } catch (Exception e) { /* e.g. Do Not Disturb policy: ignore */ }
    });
  }

  public float sysVolume() {
    try {
      int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
      return max <= 0 ? 1f : am.getStreamVolume(AudioManager.STREAM_MUSIC) / (float) max;
    } catch (Exception e) { return 1f; }
  }

  public void enqueue(final long id, final boolean next) {
    run(() -> {
      if (!lib.containsKey(id) || id == curId) return;
      q.remove(Long.valueOf(id));
      qi = q.indexOf(curId);
      int at = next ? qi + 1 : q.size();
      q.add(Math.max(0, Math.min(at, q.size())), id);
      if (!base.contains(id)) base.add(id);
      qv++;
      emit();
    });
  }

  public void release() {
    run(() -> {
      wantPlay = false;
      releasePlayer();
      abandonFocus();
      sessionOn = false;
      session.setActive(false);
      emit();
    });
  }

  /* ---------- internals (main thread only) ---------- */

  private void rebuild(long first) {
    q.clear();
    q.addAll(base);
    if (shuffle) {
      q.remove(Long.valueOf(first));
      Collections.shuffle(q);
      q.add(0, first);
    }
  }

  private void load(boolean play) {
    if (qi < 0 || qi >= q.size()) return;
    curId = q.get(qi);
    final Track t = lib.get(curId);
    if (t == null) { onError(); return; }
    wantPlay = play;
    releasePlayer();
    try {
      MediaPlayer p = new MediaPlayer();
      mp = p;
      p.setAudioAttributes(new AudioAttributes.Builder()
          .setUsage(AudioAttributes.USAGE_MEDIA)
          .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
      p.setWakeMode(ctx, PowerManager.PARTIAL_WAKE_LOCK);
      p.setVolume(vol, vol);
      p.setDataSource(ctx, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, t.id));
      p.setOnPreparedListener(m -> {
        if (m != mp) return;
        prepared = true;
        errs = 0;
        if (wantPlay) startPlayback(); else sync();
      });
      p.setOnCompletionListener(m -> { if (m == mp) onEnded(); });
      p.setOnErrorListener((m, what, extra) -> { if (m == mp) onError(); return true; });
      p.prepareAsync();
    } catch (Exception e) {
      onError();
      return;
    }
    curArt = null;
    artFor = -1;
    loadArt(t);
    sync();
  }

  private void startPlayback() {
    if (mp == null || !prepared) return;
    if (!requestFocus()) { wantPlay = false; sync(); return; }
    try { mp.setVolume(vol, vol); mp.start(); } catch (Exception e) { onError(); return; }
    wantPlay = true;
    sessionOn = true;
    PlayerService.start(ctx);
    sync();
  }

  private void resumeImpl() {
    if (mp == null) { if (qi >= 0) load(true); return; }
    wantPlay = true;
    if (prepared) startPlayback(); else sync();
  }

  private void pauseImpl() {
    wantPlay = false;
    resumeOnFocus = false;
    try { if (mp != null && prepared && mp.isPlaying()) mp.pause(); } catch (Exception e) { /* ignore */ }
    sync();
  }

  private void nextImpl(boolean auto) {
    if (q.isEmpty()) return;
    if (qi + 1 < q.size()) qi++;
    else if (repeat == 1) qi = 0;
    else if (auto) {
      wantPlay = false;
      try { if (mp != null && prepared) { mp.seekTo(0); if (mp.isPlaying()) mp.pause(); } } catch (Exception e) { /* ignore */ }
      sync();
      return;
    } else qi = 0;
    load(true);
  }

  private void onEnded() {
    if (repeat == 2) {
      try { mp.seekTo(0); mp.start(); } catch (Exception e) { load(true); }
      return;
    }
    nextImpl(true);
  }

  private void onError() {
    errFlag = true;
    errs++;
    releasePlayer();
    if (errs < 4 && qi + 1 < q.size()) { qi++; load(true); }
    else { errs = 0; wantPlay = false; sync(); }
  }

  private void seekImpl(int ms) {
    try { if (mp != null && prepared) mp.seekTo(Math.max(0, ms)); } catch (Exception e) { /* ignore */ }
    sync();
  }

  private void releasePlayer() {
    prepared = false;
    if (mp != null) {
      MediaPlayer p = mp;
      mp = null;
      try { p.reset(); } catch (Exception e) { /* ignore */ }
      try { p.release(); } catch (Exception e) { /* ignore */ }
    }
  }

  /* ---------- audio focus ---------- */

  private final AudioManager.OnAudioFocusChangeListener focusL = change -> {
    switch (change) {
      case AudioManager.AUDIOFOCUS_LOSS:
        hasFocus = false;
        pauseImpl();
        break;
      case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT:
        if (isPlaying()) {
          resumeOnFocus = true;
          try { mp.pause(); } catch (Exception e) { /* ignore */ }
          sync();
        }
        break;
      case AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK:
        if (mp != null) mp.setVolume(vol * 0.25f, vol * 0.25f);
        break;
      case AudioManager.AUDIOFOCUS_GAIN:
        if (mp != null) mp.setVolume(vol, vol);
        if (resumeOnFocus) {
          resumeOnFocus = false;
          try { if (mp != null && prepared) mp.start(); } catch (Exception e) { /* ignore */ }
          sync();
        }
        break;
      default:
        break;
    }
  };

  private boolean requestFocus() {
    if (hasFocus) return true;
    int r;
    if (Build.VERSION.SDK_INT >= 26) {
      if (focusReq == null) {
        focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setOnAudioFocusChangeListener(focusL, main)
            .build();
      }
      r = am.requestAudioFocus(focusReq);
    } else {
      r = am.requestAudioFocus(focusL, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
    }
    hasFocus = r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
    return hasFocus || r == AudioManager.AUDIOFOCUS_REQUEST_DELAYED;
  }

  private void abandonFocus() {
    if (!hasFocus) return;
    hasFocus = false;
    if (Build.VERSION.SDK_INT >= 26) { if (focusReq != null) am.abandonAudioFocusRequest(focusReq); }
    else am.abandonAudioFocus(focusL);
  }

  /* ---------- artwork for the lock screen / notification ---------- */

  private void loadArt(final Track t) {
    artIo.execute(() -> {
      File f = Art.file(ctx, t.id, t.albumId, t.path, 512);
      final Bitmap bm = f == null ? null : BitmapFactory.decodeFile(f.getAbsolutePath());
      main.post(() -> {
        if (curId == t.id) { curArt = bm; artFor = t.id; sync(); }
      });
    });
  }

  /* ---------- session / service / listener ---------- */

  private void sync() {
    updateSession();
    PlayerService s = PlayerService.svc;
    if (s != null) s.refresh();
    emit();
  }

  private void emit() {
    Listener l = listener;
    if (l != null) l.onState();
  }

  private void updateSession() {
    Track t = lib.get(curId);
    MediaMetadata.Builder mb = new MediaMetadata.Builder();
    if (t != null) {
      mb.putString(MediaMetadata.METADATA_KEY_TITLE, t.title);
      mb.putString(MediaMetadata.METADATA_KEY_ARTIST, t.artist);
      mb.putString(MediaMetadata.METADATA_KEY_ALBUM, t.album);
      mb.putLong(MediaMetadata.METADATA_KEY_DURATION, t.dur);
      if (curArt != null && artFor == t.id) mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, curArt);
    }
    session.setMetadata(mb.build());
    boolean pl = isPlaying();
    int st = pl ? PlaybackState.STATE_PLAYING
        : (wantPlay && !prepared ? PlaybackState.STATE_BUFFERING : PlaybackState.STATE_PAUSED);
    long actions = PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE
        | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
        | PlaybackState.ACTION_SEEK_TO | PlaybackState.ACTION_STOP;
    session.setPlaybackState(new PlaybackState.Builder()
        .setActions(actions).setState(st, (long) pos(), pl ? 1f : 0f).build());
    session.setActive(t != null && sessionOn);
  }

  /* ---------- getters ---------- */

  public boolean isPlaying() {
    try { return mp != null && prepared && mp.isPlaying(); } catch (Exception e) { return false; }
  }
  public boolean wantsPlay() { return wantPlay; }
  /** What the play/pause button should show: really playing, or about to (track still loading). */
  public boolean showsPlaying() { return isPlaying() || (wantPlay && mp != null && !prepared); }
  public int libVersion() { return libv; }
  public long curId() { return curId; }
  public int qi() { return qi; }
  public int qSize() { return q.size(); }
  public int qv() { return qv; }
  public boolean shuffle() { return shuffle; }
  public int repeat() { return repeat; }
  public Track current() { return lib.get(curId); }
  public Bitmap art() { return artFor == curId ? curArt : null; }
  public MediaSession.Token token() { return session.getSessionToken(); }
  public List<Long> qSnapshot() { return new ArrayList<>(q); }
  public int pos() {
    try { return mp != null && prepared ? mp.getCurrentPosition() : 0; } catch (Exception e) { return 0; }
  }
  public int dur() {
    try {
      if (mp != null && prepared) return mp.getDuration();
    } catch (Exception e) { /* ignore */ }
    Track t = lib.get(curId);
    return t == null ? 0 : (int) t.dur;
  }
  public boolean takeErr() { boolean e = errFlag; errFlag = false; return e; }
}

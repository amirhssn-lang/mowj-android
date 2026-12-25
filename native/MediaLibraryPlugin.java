package app.mowj.player;

import android.Manifest;
import android.database.Cursor;
import android.os.Build;
import android.provider.MediaStore;
import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;
import java.io.File;
import java.io.RandomAccessFile;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(
  name = "MediaLibrary",
  permissions = {
    @Permission(alias = "audio33", strings = { Manifest.permission.READ_MEDIA_AUDIO }),
    @Permission(alias = "audioOld", strings = { Manifest.permission.READ_EXTERNAL_STORAGE }),
    @Permission(alias = "notif", strings = { Manifest.permission.POST_NOTIFICATIONS })
  }
)
public class MediaLibraryPlugin extends Plugin {

  private final ExecutorService ex = Executors.newFixedThreadPool(2);
  private PlayerCore core;

  @Override
  public void load() {
    core = PlayerCore.get(getContext());
    core.listener = () -> { if (MainActivity.visible) notifyListeners("state", stateObj(false)); };
  }

  private String audioAlias() {
    return Build.VERSION.SDK_INT >= 33 ? "audio33" : "audioOld";
  }

  /* ---------------- library ---------------- */

  @PluginMethod
  public void getSongs(PluginCall call) {
    if (getPermissionState(audioAlias()) != PermissionState.GRANTED) {
      requestPermissionForAlias(audioAlias(), call, "audioResult");
      return;
    }
    loadSongs(call);
  }

  @PermissionCallback
  private void audioResult(PluginCall call) {
    if (getPermissionState(audioAlias()) == PermissionState.GRANTED) loadSongs(call);
    else call.reject("denied");
  }

  private void loadSongs(final PluginCall call) {
    ex.execute(() -> {
      try {
        JSArray arr = new JSArray();
        HashMap<Long, PlayerCore.Track> fresh = new HashMap<>();
        String[] cols = {
          MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
          MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.ALBUM_ID, MediaStore.Audio.Media.DURATION,
          MediaStore.Audio.Media.DATA, MediaStore.Audio.Media.DATE_ADDED, MediaStore.Audio.Media.TRACK
        };
        Cursor c = getContext().getContentResolver().query(
          MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, cols,
          MediaStore.Audio.Media.IS_MUSIC + " != 0", null,
          MediaStore.Audio.Media.DATE_ADDED + " DESC");
        if (c != null) {
          try {
            while (c.moveToNext()) {
              String path = c.getString(6);
              long dur = c.getLong(5);
              if (path == null || dur < 1000) continue;
              PlayerCore.Track t = new PlayerCore.Track();
              t.id = c.getLong(0);
              t.title = c.getString(1) == null ? "" : c.getString(1);
              t.artist = c.getString(2) == null ? "" : c.getString(2);
              t.album = c.getString(3) == null ? "" : c.getString(3);
              t.albumId = c.getLong(4);
              t.dur = dur;
              t.path = path;
              fresh.put(t.id, t);
              JSArray row = new JSArray();
              row.put(t.id);
              row.put(t.title);
              row.put(t.artist);
              row.put(t.album);
              row.put(t.albumId);
              row.put(t.dur);
              row.put(c.getLong(7));
              row.put(c.getInt(8));
              arr.put(row);
            }
          } finally {
            c.close();
          }
        }
        core.lib.putAll(fresh);
        core.lib.keySet().retainAll(fresh.keySet());
        Art.trim(getContext());
        JSObject ret = new JSObject();
        ret.put("songs", arr);
        call.resolve(ret);
      } catch (Exception e) {
        call.reject("query failed: " + e.getMessage());
      }
    });
  }

  /* Capacitor's call.getLong() returns null for numbers that fit in an int, so all numbers are read this way. */
  private static long num(PluginCall call, String key) {
    return call.getData().optLong(key, -1L);
  }

  @PluginMethod
  public void getArt(final PluginCall call) {
    final long sid = num(call, "songId");
    final int size = call.getData().optInt("size", 256);
    final PlayerCore.Track t = core.lib.get(sid);
    if (t == null) {
      JSObject r = new JSObject();
      r.put("why", "unknown song " + sid);
      call.resolve(r);
      return;
    }
    ex.execute(() -> {
      JSObject r = new JSObject();
      try {
        File f = Art.file(getContext(), t.id, t.albumId, t.path, size);
        String d = f == null ? null : Art.dataUri(f);
        if (d != null) r.put("data", d); else r.put("why", "none");
      } catch (Throwable e) {
        Art.lastError = "getArt: " + e;
        r.put("why", "error");
      }
      call.resolve(r);
    });
  }

  @PluginMethod
  public void getLyrics(final PluginCall call) {
    final PlayerCore.Track t = core.lib.get(num(call, "id"));
    if (t == null) { call.resolve(new JSObject()); return; }
    ex.execute(() -> {
      JSObject r = new JSObject();
      r.put("text", readLyrics(t.path));
      call.resolve(r);
    });
  }

  @PluginMethod
  public void diag(PluginCall call) {
    JSObject o = new JSObject();
    o.put("sdk", Build.VERSION.SDK_INT);
    o.put("audioPermission", getPermissionState(audioAlias()) == PermissionState.GRANTED);
    o.put("songs", core.lib.size());
    o.put("coversOk", Art.OK.get());
    o.put("songsWithoutCover", Art.MISS.get());
    o.put("lastCoverError", Art.lastError);
    call.resolve(o);
  }

  private static String readLyrics(String path) {
    try {
      File lrc = new File(path.replaceAll("\\.[^./]+$", "") + ".lrc");
      if (lrc.exists() && lrc.length() < 500000) {
        byte[] b = new byte[(int) lrc.length()];
        RandomAccessFile f = new RandomAccessFile(lrc, "r");
        try { f.readFully(b); } finally { f.close(); }
        return new String(b, Charset.forName("UTF-8"));
      }
    } catch (Exception e) { /* fall through */ }
    RandomAccessFile f = null;
    try {
      f = new RandomAccessFile(path, "r");
      byte[] h = new byte[10];
      if (f.read(h) < 10 || h[0] != 'I' || h[1] != 'D' || h[2] != '3') return "";
      int ver = h[3] & 0xff;
      int size = ((h[6] & 0x7f) << 21) | ((h[7] & 0x7f) << 14) | ((h[8] & 0x7f) << 7) | (h[9] & 0x7f);
      int lim = Math.min(size, 3000000);
      byte[] b = new byte[lim];
      f.readFully(b);
      int p = 0;
      while (p + 10 <= lim) {
        if (b[p] == 0) break;
        String id = new String(b, p, 4, Charset.forName("ISO-8859-1"));
        int sz = ver == 4
          ? ((b[p + 4] & 0x7f) << 21) | ((b[p + 5] & 0x7f) << 14) | ((b[p + 6] & 0x7f) << 7) | (b[p + 7] & 0x7f)
          : ((b[p + 4] & 0xff) << 24) | ((b[p + 5] & 0xff) << 16) | ((b[p + 6] & 0xff) << 8) | (b[p + 7] & 0xff);
        if (sz <= 0 || p + 10 + sz > lim) break;
        if (id.equals("USLT")) {
          int s = p + 10, end = p + 10 + sz, enc = b[s] & 0xff, i = s + 4;
          if (enc == 0 || enc == 3) { while (i < end && b[i] != 0) i++; i++; }
          else { while (i + 1 < end && !(b[i] == 0 && b[i + 1] == 0)) i += 2; i += 2; }
          String cs = enc == 1 ? "UTF-16" : enc == 2 ? "UTF-16BE" : enc == 3 ? "UTF-8" : "ISO-8859-1";
          if (i >= end) return "";
          String txt = new String(b, i, end - i, Charset.forName(cs));
          if (enc == 0 && txt.indexOf('\u00c3') >= 0) txt = new String(b, i, end - i, Charset.forName("UTF-8"));
          return txt.replace("\0", "").trim();
        }
        p += 10 + sz;
      }
    } catch (Exception e) { /* none */ } finally {
      try { if (f != null) f.close(); } catch (Exception e) { /* ignore */ }
    }
    return "";
  }

  /* ---------------- permissions & window insets ---------------- */

  @PluginMethod
  public void requestNotif(PluginCall call) {
    if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notif") != PermissionState.GRANTED) {
      requestPermissionForAlias("notif", call, "notifResult");
    } else {
      call.resolve();
    }
  }

  @PermissionCallback
  private void notifResult(PluginCall call) { call.resolve(); }

  @PluginMethod
  public void getInsets(PluginCall call) {
    JSObject o = new JSObject();
    o.put("top", MainActivity.insTop);
    o.put("bottom", MainActivity.insBottom);
    o.put("kb", MainActivity.insKb);
    call.resolve(o);
  }

  /* ---------------- playback ---------------- */

  private JSObject stateObj(boolean full) {
    JSObject o = new JSObject();
    o.put("cur", core.curId());
    o.put("playing", core.showsPlaying());
    o.put("want", core.wantsPlay());
    o.put("qi", core.qi());
    o.put("qn", core.qSize());
    o.put("qv", core.qv());
    o.put("pos", core.pos());
    o.put("dur", core.dur());
    o.put("shuffle", core.shuffle());
    o.put("repeat", core.repeat());
    o.put("vol", core.sysVolume());
    o.put("libv", core.libVersion());
    o.put("err", core.takeErr());
    if (full) {
      JSArray a = new JSArray();
      for (Long id : core.qSnapshot()) a.put(id.longValue());
      o.put("q", a);
    }
    return o;
  }

  @PluginMethod
  public void state(final PluginCall call) {
    final boolean full = call.getBoolean("full", false);
    core.run(() -> call.resolve(stateObj(full)));
  }

  @PluginMethod
  public void play(PluginCall call) {
    JSArray arr = call.getArray("ids");
    long start = num(call, "start");
    boolean sh = call.getBoolean("shuffle", false);
    if (arr == null) { call.reject("ids required"); return; }
    ArrayList<Long> ids = new ArrayList<>();
    try {
      List<Object> l = arr.toList();
      for (Object o : l) ids.add(((Number) o).longValue());
    } catch (Exception e) {
      call.reject("bad ids");
      return;
    }
    core.play(ids, start, sh);
    call.resolve();
  }

  @PluginMethod public void toggle(PluginCall call) { core.toggle(); call.resolve(); }
  @PluginMethod public void next(PluginCall call) { core.next(false); call.resolve(); }
  @PluginMethod public void prev(PluginCall call) { core.prev(); call.resolve(); }

  @PluginMethod
  public void seek(PluginCall call) {
    int pos = call.getData().optInt("pos", -1);
    if (pos >= 0) core.seek(pos);
    call.resolve();
  }

  @PluginMethod
  public void jump(PluginCall call) {
    core.jump(call.getData().optInt("index", -1));
    call.resolve();
  }

  @PluginMethod
  public void setShuffle(PluginCall call) {
    core.setShuffle(call.getData().optBoolean("on", false));
    call.resolve();
  }

  @PluginMethod
  public void setRepeat(PluginCall call) {
    core.setRepeat(call.getData().optInt("mode", 0));
    call.resolve();
  }

  @PluginMethod
  public void setVolume(PluginCall call) {
    core.setSysVolume((float) call.getData().optDouble("v", 1.0));
    call.resolve();
  }

  @PluginMethod
  public void enqueue(PluginCall call) {
    long id = num(call, "id");
    if (id >= 0) core.enqueue(id, call.getData().optBoolean("next", false));
    call.resolve();
  }
}

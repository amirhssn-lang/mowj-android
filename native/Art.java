package app.mowj.player;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/** Cover art: four independent sources, on-disk JPEG cache, nothing kept in memory. */
public final class Art {
  private Art() {}

  static final AtomicInteger OK = new AtomicInteger();
  static final AtomicInteger MISS = new AtomicInteger();
  static volatile String lastError = "";
  /* misses are remembered only while the app runs, so a fix or a new file is picked up on restart */
  private static final Set<String> NONE = Collections.synchronizedSet(new HashSet<String>());

  private static void note(String where, Throwable t) {
    lastError = where + ": " + t.getClass().getSimpleName() + " " + t.getMessage();
  }

  private static Bitmap thumb(Context c, Uri u, int size) {
    try {
      return c.getContentResolver().loadThumbnail(u, new Size(size, size), null);
    } catch (Throwable t) {
      note("thumbnail", t);
      return null;
    }
  }

  private static Bitmap embedded(Context c, Uri uri, String path, int size) {
    MediaMetadataRetriever r = new MediaMetadataRetriever();
    try {
      if (uri != null) r.setDataSource(c, uri); else r.setDataSource(path);
      byte[] pic = r.getEmbeddedPicture();
      if (pic == null) return null;
      BitmapFactory.Options o = new BitmapFactory.Options();
      o.inJustDecodeBounds = true;
      BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
      int s = 1;
      while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2;
      BitmapFactory.Options o2 = new BitmapFactory.Options();
      o2.inSampleSize = s;
      return BitmapFactory.decodeByteArray(pic, 0, pic.length, o2);
    } catch (Throwable t) {
      note(uri != null ? "embedded(uri)" : "embedded(path)", t);
      return null;
    } finally {
      try { r.release(); } catch (Throwable t) { /* ignore */ }
    }
  }

  static Bitmap loadBitmap(Context c, long songId, long albumId, String path, int size) {
    Uri song = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);
    Bitmap b = null;
    if (Build.VERSION.SDK_INT >= 29) b = thumb(c, song, size);
    if (b == null) b = embedded(c, song, path, size);
    if (b == null && path != null) b = embedded(c, null, path, size);
    if (b == null && albumId > 0) {
      Uri album = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albums"), albumId);
      if (Build.VERSION.SDK_INT >= 29) b = thumb(c, album, size);
      if (b == null) {
        try {
          java.io.InputStream in = c.getContentResolver().openInputStream(
              ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albumart"), albumId));
          if (in != null) {
            try { b = BitmapFactory.decodeStream(in); } finally { in.close(); }
          }
        } catch (Throwable t) {
          note("albumart", t);
        }
      }
    }
    return b;
  }

  /** Hardware bitmaps cannot be processed in software; large ones are scaled down. */
  private static Bitmap prepare(Bitmap b, int size) {
    if (Build.VERSION.SDK_INT >= 26 && b.getConfig() == Bitmap.Config.HARDWARE) {
      Bitmap soft = b.copy(Bitmap.Config.ARGB_8888, false);
      if (soft != null) { b.recycle(); b = soft; }
    }
    int w = b.getWidth(), h = b.getHeight(), m = Math.max(w, h);
    if (m <= size || w <= 0 || h <= 0) return b;
    float f = (float) size / m;
    Bitmap s = Bitmap.createScaledBitmap(b, Math.max(1, Math.round(w * f)), Math.max(1, Math.round(h * f)), true);
    if (s != b) b.recycle();
    return s;
  }

  /** Returns a cached JPEG of this album's cover at roughly the given size, or null if it has none. */
  public static File file(Context c, long songId, long albumId, String path, int size) {
    String key = (albumId > 0 ? "a" + albumId : "s" + songId) + "_" + size;
    File f = new File(c.getCacheDir(), "art4_" + key + ".jpg");
    if (f.exists() && f.length() > 0) { OK.incrementAndGet(); return f; }
    if (NONE.contains(key + "#" + songId)) return null;
    Bitmap b = loadBitmap(c, songId, albumId, path, size);
    if (b == null) {
      NONE.add(key + "#" + songId);
      MISS.incrementAndGet();
      return null;
    }
    File tmp = new File(c.getCacheDir(), "art4_" + key + "_" + System.nanoTime() + ".tmp");
    try {
      b = prepare(b, size);
      FileOutputStream o = new FileOutputStream(tmp);
      try {
        if (!b.compress(Bitmap.CompressFormat.JPEG, 88, o)) throw new IllegalStateException("compress failed");
      } finally {
        o.close();
      }
      b.recycle();
      if (!tmp.renameTo(f)) return tmp;
      OK.incrementAndGet();
      return f;
    } catch (Throwable t) {
      note("write", t);
      tmp.delete();
      return null;
    }
  }

  /** Keeps the on-disk cover cache bounded (oldest files are deleted first). */
  public static void trim(Context c) {
    try {
      File[] fs = c.getCacheDir().listFiles();
      if (fs == null || fs.length < 900) return;
      java.util.Arrays.sort(fs, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
      for (int i = 0; i < fs.length - 600; i++) {
        if (fs[i].getName().startsWith("art")) fs[i].delete();
      }
    } catch (Exception e) { /* ignore */ }
  }

  public static String dataUri(File f) {
    try {
      byte[] buf = new byte[(int) f.length()];
      FileInputStream in = new FileInputStream(f);
      try {
        int off = 0;
        while (off < buf.length) {
          int r = in.read(buf, off, buf.length - off);
          if (r < 0) break;
          off += r;
        }
      } finally {
        in.close();
      }
      return "data:image/jpeg;base64," + Base64.encodeToString(buf, Base64.NO_WRAP);
    } catch (Exception e) {
      note("read", e);
      return null;
    }
  }
}

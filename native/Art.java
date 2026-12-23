package app.mowj.player;

import android.content.ContentUris;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Base64;
import android.util.Size;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/** Cover-art extraction with an on-disk JPEG cache (no art is kept in memory). */
public final class Art {
  private Art() {}

  static Bitmap loadBitmap(Context c, long songId, long albumId, String path, int size) {
    Bitmap b = null;
    if (Build.VERSION.SDK_INT >= 29) {
      try {
        Uri u = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, songId);
        b = c.getContentResolver().loadThumbnail(u, new Size(size, size), null);
      } catch (Exception e) { b = null; }
      if (b == null && albumId > 0) {
        try {
          Uri u = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albums"), albumId);
          b = c.getContentResolver().loadThumbnail(u, new Size(size, size), null);
        } catch (Exception e) { b = null; }
      }
    }
    if (b == null && path != null) {
      MediaMetadataRetriever r = new MediaMetadataRetriever();
      try {
        r.setDataSource(path);
        byte[] pic = r.getEmbeddedPicture();
        if (pic != null) {
          BitmapFactory.Options o = new BitmapFactory.Options();
          o.inJustDecodeBounds = true;
          BitmapFactory.decodeByteArray(pic, 0, pic.length, o);
          int s = 1;
          while (o.outWidth / (s * 2) >= size && o.outHeight / (s * 2) >= size) s *= 2;
          BitmapFactory.Options o2 = new BitmapFactory.Options();
          o2.inSampleSize = s;
          b = BitmapFactory.decodeByteArray(pic, 0, pic.length, o2);
        }
      } catch (Exception e) {
        b = null;
      } finally {
        try { r.release(); } catch (Exception e) { /* ignore */ }
      }
    }
    return b;
  }

  /** Returns a cached JPEG for this album at the given size (optionally tiny + grayscale), or null. */
  public static File file(Context c, long songId, long albumId, String path, int size, boolean gray) {
    String key = (albumId > 0 ? "a" + albumId : "s" + songId) + "_" + size + (gray ? "g" : "");
    File f = new File(c.getCacheDir(), "art3_" + key + ".jpg");
    File none = new File(c.getCacheDir(), "art3_" + key + ".none");
    if (f.exists() && f.length() > 0) return f;
    if (none.exists()) return null;
    Bitmap b = loadBitmap(c, songId, albumId, path, gray ? 128 : size);
    if (b == null) {
      try { none.createNewFile(); } catch (Exception e) { /* ignore */ }
      return null;
    }
    Bitmap out = b;
    if (gray) {
      Bitmap sc = Bitmap.createScaledBitmap(b, size, size, true);
      Bitmap g = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
      Canvas cv = new Canvas(g);
      Paint p = new Paint();
      ColorMatrix cm = new ColorMatrix();
      cm.setSaturation(0f);
      p.setColorFilter(new ColorMatrixColorFilter(cm));
      cv.drawBitmap(sc, 0, 0, p);
      if (sc != b) sc.recycle();
      out = g;
    }
    FileOutputStream o = null;
    try {
      o = new FileOutputStream(f);
      out.compress(Bitmap.CompressFormat.JPEG, gray ? 80 : 88, o);
      o.flush();
    } catch (Exception e) {
      f.delete();
      f = null;
    } finally {
      try { if (o != null) o.close(); } catch (Exception e) { /* ignore */ }
      if (b != out) b.recycle();
      out.recycle();
    }
    return f;
  }

  /** Keeps the on-disk cover cache bounded (oldest files are deleted first). */
  public static void trim(Context c) {
    try {
      File[] fs = c.getCacheDir().listFiles();
      if (fs == null || fs.length < 900) return;
      java.util.Arrays.sort(fs, (x, y) -> Long.compare(x.lastModified(), y.lastModified()));
      for (int i = 0; i < fs.length - 600; i++) {
        if (fs[i].getName().startsWith("art3_")) fs[i].delete();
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
      return null;
    }
  }
}

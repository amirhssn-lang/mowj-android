package app.mowj.player;

import android.Manifest;
import android.content.ContentUris;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.util.Size;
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
import java.io.FileOutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@CapacitorPlugin(
  name = "MediaLibrary",
  permissions = {
    @Permission(alias = "audio33", strings = { Manifest.permission.READ_MEDIA_AUDIO }),
    @Permission(alias = "audioOld", strings = { Manifest.permission.READ_EXTERNAL_STORAGE })
  }
)
public class MediaLibraryPlugin extends Plugin {

  private final ExecutorService ex = Executors.newFixedThreadPool(2);

  private String alias() {
    return Build.VERSION.SDK_INT >= 33 ? "audio33" : "audioOld";
  }

  @PluginMethod
  public void getSongs(PluginCall call) {
    if (getPermissionState(alias()) != PermissionState.GRANTED) {
      requestPermissionForAlias(alias(), call, "permResult");
      return;
    }
    load(call);
  }

  @PermissionCallback
  private void permResult(PluginCall call) {
    if (getPermissionState(alias()) == PermissionState.GRANTED) {
      load(call);
    } else {
      call.reject("denied");
    }
  }

  private void load(final PluginCall call) {
    ex.execute(() -> {
      try {
        JSArray arr = new JSArray();
        String[] cols = {
          MediaStore.Audio.Media._ID,
          MediaStore.Audio.Media.TITLE,
          MediaStore.Audio.Media.ARTIST,
          MediaStore.Audio.Media.ALBUM,
          MediaStore.Audio.Media.ALBUM_ID,
          MediaStore.Audio.Media.DURATION,
          MediaStore.Audio.Media.DATA,
          MediaStore.Audio.Media.DATE_ADDED,
          MediaStore.Audio.Media.TRACK
        };
        Cursor c = getContext().getContentResolver().query(
          MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
          cols,
          MediaStore.Audio.Media.IS_MUSIC + " != 0",
          null,
          MediaStore.Audio.Media.DATE_ADDED + " DESC"
        );
        if (c != null) {
          try {
            while (c.moveToNext()) {
              String path = c.getString(6);
              if (path == null) continue;
              JSArray row = new JSArray();
              row.put(c.getLong(0));
              row.put(c.getString(1) == null ? "" : c.getString(1));
              row.put(c.getString(2) == null ? "" : c.getString(2));
              row.put(c.getString(3) == null ? "" : c.getString(3));
              row.put(c.getLong(4));
              row.put(c.getLong(5));
              row.put(path);
              row.put(c.getLong(7));
              row.put(c.getInt(8));
              arr.put(row);
            }
          } finally {
            c.close();
          }
        }
        JSObject ret = new JSObject();
        ret.put("songs", arr);
        call.resolve(ret);
      } catch (Exception e) {
        call.reject("query failed: " + e.getMessage());
      }
    });
  }

  @PluginMethod
  public void getArt(final PluginCall call) {
    final Long albumId = call.getLong("albumId");
    final int size = call.getInt("size", 400);
    if (albumId == null) {
      call.reject("albumId required");
      return;
    }
    ex.execute(() -> {
      JSObject r = new JSObject();
      try {
        File f = new File(getContext().getCacheDir(), "art_" + albumId + "_" + size + ".jpg");
        if (!f.exists() && Build.VERSION.SDK_INT >= 29) {
          Uri u = ContentUris.withAppendedId(Uri.parse("content://media/external/audio/albums"), albumId);
          Bitmap b = getContext().getContentResolver().loadThumbnail(u, new Size(size, size), null);
          FileOutputStream o = new FileOutputStream(f);
          try {
            b.compress(Bitmap.CompressFormat.JPEG, 85, o);
          } finally {
            o.close();
          }
          b.recycle();
        }
        if (f.exists()) r.put("path", f.getAbsolutePath());
      } catch (Exception e) {
        // no artwork for this album
      }
      call.resolve(r);
    });
  }
}

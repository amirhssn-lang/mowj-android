#!/usr/bin/env bash
set -e
J=android/app/src/main/java/app/mowj/player
R=android/app/src/main/res
cp native/MainActivity.java native/MediaLibraryPlugin.java $J/
python3 - <<'PY'
p='android/app/src/main/AndroidManifest.xml'
s=open(p).read()
perm='<uses-permission android:name="android.permission.READ_MEDIA_AUDIO" />\n    <uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />\n    '
if 'READ_MEDIA_AUDIO' not in s:
    s=s.replace('<application',perm+'<application',1)
open(p,'w').write(s)
PY
mkdir -p $R/values $R/drawable $R/mipmap-anydpi-v26
cp native/mowj_res.xml $R/values/mowj_res.xml
cp native/mowj_fg.xml $R/drawable/mowj_fg.xml
for f in ic_launcher ic_launcher_round; do
cat > $R/mipmap-anydpi-v26/$f.xml <<'X'
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@color/mowj_bg"/>
    <foreground android:drawable="@drawable/mowj_fg"/>
</adaptive-icon>
X
done

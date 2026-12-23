#!/usr/bin/env bash
set -e
J=android/app/src/main/java/app/mowj/player
R=android/app/src/main/res
cp native/MainActivity.java native/MediaLibraryPlugin.java native/PlayerCore.java native/PlayerService.java native/Art.java $J/
mkdir -p $R/values $R/drawable $R/mipmap-anydpi-v26
cp native/mowj_res.xml $R/values/mowj_res.xml
cp native/mowj_bg.xml native/mowj_fg.xml native/ic_stat_mowj.xml $R/drawable/
for f in ic_launcher ic_launcher_round; do
cat > $R/mipmap-anydpi-v26/$f.xml <<'X'
<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/mowj_bg"/>
    <foreground android:drawable="@drawable/mowj_fg"/>
    <monochrome android:drawable="@drawable/mowj_fg"/>
</adaptive-icon>
X
done
python3 - <<'PY'
import re
p='android/app/src/main/AndroidManifest.xml'
s=open(p).read()
perms=['android.permission.READ_MEDIA_AUDIO','android.permission.FOREGROUND_SERVICE','android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK','android.permission.POST_NOTIFICATIONS','android.permission.WAKE_LOCK']
add=''.join('<uses-permission android:name="%s" />\n    '%x for x in perms if x not in s)
if 'READ_EXTERNAL_STORAGE' not in s:
    add+='<uses-permission android:name="android.permission.READ_EXTERNAL_STORAGE" android:maxSdkVersion="32" />\n    '
s=s.replace('<application',add+'<application',1)
if 'appCategory' not in s:
    s=s.replace('<application','<application android:appCategory="audio"',1)
if 'PlayerService' not in s:
    svc='<service android:name="app.mowj.player.PlayerService" android:exported="false" android:foregroundServiceType="mediaPlayback" />\n    '
    s=s.replace('</application>',svc+'</application>',1)
open(p,'w').write(s)
# black launch background (best effort)
try:
    sp='android/app/src/main/res/values/styles.xml'
    t=open(sp).read()
    t=t.replace('@drawable/splash','@color/mowj_bg')
    m=re.search(r'<style name="AppTheme.NoActionBarLaunch"[^>]*>',t)
    if m and 'Theme.SplashScreen' in m.group(0) and 'windowSplashScreenBackground' not in t:
        t=t[:m.end()]+'\n        <item name="windowSplashScreenBackground">@color/mowj_bg</item>'+t[m.end():]
    open(sp,'w').write(t)
except Exception as e:
    print('styles patch skipped',e)
PY

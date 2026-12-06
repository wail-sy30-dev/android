mkdir -p out
adb shell getprop ro.product.cpu.abilist > out/abilist.txt
adb install -r app.apk > out/install.txt 2>&1
PKG=$(aapt2 dump packagename app.apk 2>/dev/null || true)
echo "pkg=$PKG" >> out/install.txt
adb logcat -c
adb shell monkey -p "${PKG:-org.telegram.messenger.web}" -c android.intent.category.LAUNCHER 1 > out/launch.txt 2>&1
sleep 25
adb exec-out screencap -p > out/s1.png
adb logcat -d > out/logcat.txt
adb shell pm list packages | grep -i -E "telegram|entiny|aboo" > out/pkgs.txt

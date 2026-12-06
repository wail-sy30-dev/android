mkdir -p out
adb shell getprop ro.product.cpu.abilist > out/abilist.txt
adb install -r app.apk > out/install.txt 2>&1
adb logcat -c
python3 scripts/drv.py > out/drv.out 2>&1
adb logcat -d > out/logcat.txt
adb shell pm list packages | grep -i -E "telegram|entiny|aboo" > out/pkgs.txt

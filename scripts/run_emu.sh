mkdir -p out
adb shell getprop ro.product.cpu.abilist > out/abilist.txt
adb install -r app.apk > out/install.txt 2>&1
adb logcat -c
python3 scripts/drv.py > out/drv.out 2>&1
adb root > out/root.txt 2>&1; sleep 3
adb shell 'cat /data/data/ua.entaytion.entinygram/files/pn_f1.log' > out/pn_f1.log 2>&1
adb shell 'ls -la /data/data/ua.entaytion.entinygram/files /data/data/ua.entaytion.entinygram/shared_prefs' > out/ls_files.txt 2>&1
adb logcat -d > out/logcat.txt
adb shell pm list packages | grep -i -E "telegram|entiny|aboo" > out/pkgs.txt

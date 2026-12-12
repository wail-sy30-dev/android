package org.telegram.messenger;

import android.os.Build;

public class LanguageDetector {
    public interface StringCallback {
        void run(String str);
    }
    public interface ExceptionCallback {
        void run(Exception e);
    }

    public static boolean hasSupport() {
        // MLKit's language-id native library can abort the whole process on emulators,
        // including x86_64 images using ARM translation. Never enter it on an emulator.
        if (isEmulator() || isX86Abi()) {
            return false;
        }
        return true;
    }

    private static boolean isEmulator() {
        String fp = Build.FINGERPRINT;
        if (fp != null && (fp.contains("generic") || fp.toLowerCase().contains("emulator"))) {
            return true;
        }
        String model = Build.MODEL;
        if (model != null && (model.contains("Emulator")
                || model.contains("Android SDK built for")
                || model.toLowerCase().contains("google_sdk"))) {
            return true;
        }
        String brand = Build.BRAND;
        if (brand != null && brand.toLowerCase().contains("generic")) {
            return true;
        }
        String device = Build.DEVICE;
        if (device != null && device.toLowerCase().contains("generic")) {
            return true;
        }
        String hardware = Build.HARDWARE;
        if (hardware != null && (hardware.contains("goldfish") || hardware.contains("ranchu"))) {
            return true;
        }
        String product = Build.PRODUCT;
        if (product != null && (product.contains("emulator") || product.contains("google_sdk"))) {
            return true;
        }
        String manufacturer = Build.MANUFACTURER;
        if (manufacturer != null && manufacturer.toLowerCase().contains("emulator")) {
            return true;
        }
        String host = Build.HOST;
        return host != null && host.toLowerCase().contains("emulator");
    }

    private static boolean isX86Abi() {
        String[] abis = Build.SUPPORTED_ABIS;
        if (abis != null && abis.length > 0) {
            for (String abi : abis) {
                if (abi != null && abi.startsWith("x86")) {
                    return true;
                }
            }
        }
        return false;
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail) {
        detectLanguage(text, onSuccess, onFail, false);
    }

    public static void detectLanguage(String text, StringCallback onSuccess, ExceptionCallback onFail, boolean initializeFirst) {
        try {
            if (initializeFirst) {
                com.google.mlkit.common.sdkinternal.MlKitContext.zza(ApplicationLoader.applicationContext);
            }
            com.google.mlkit.nl.languageid.LanguageIdentification.getClient()
                .identifyLanguage(text)
                .addOnSuccessListener(str -> {
                    if (onSuccess != null) {
                        onSuccess.run(str);
                    }
                })
                .addOnFailureListener(e -> {
                    if (onFail != null) {
                        onFail.run(e);
                    }
                });
        } catch (IllegalStateException e) {
            if (!initializeFirst) {
                detectLanguage(text, onSuccess, onFail, true);
            } else {
                if (onFail != null) {
                    onFail.run(e);
                }
                FileLog.e(e, false);
            }
        } catch (Exception e) {
            if (onFail != null) {
                onFail.run(e);
            }
            FileLog.e(e);
        } catch (Throwable t) {
            if (onFail != null) {
                onFail.run(null);
            }
            FileLog.e(t, false);
        }
    }
}

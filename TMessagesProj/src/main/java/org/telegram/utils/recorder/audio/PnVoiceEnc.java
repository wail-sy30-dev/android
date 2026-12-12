package org.telegram.utils.recorder.audio;

import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

public final class PnVoiceEnc {
    public static boolean encode(File out, short[] pcm48k) {
        AudioRecorderNative enc = AudioRecorderNative.create(out, 48000, null, 0, 0);
        if (enc == null) return false;
        boolean ok = true;
        try {
            ByteBuffer fb = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder());
            for (int s = 0; s < pcm48k.length && ok; s += 960) {
                fb.clear();
                for (int i = 0; i < 960; i++) fb.putShort(s + i < pcm48k.length ? pcm48k[s + i] : 0);
                fb.position(0);
                fb.limit(1920);
                ok = enc.writeFrame(fb, 1920) != 0;
            }
            enc.flush();
        } finally {
            boolean fin = enc.finish();
            ok = ok && fin;
            enc.recycle();
        }
        return ok;
    }
}

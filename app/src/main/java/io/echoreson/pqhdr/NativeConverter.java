package io.echoreson.pqhdr;

import java.io.File;
import java.io.IOException;

final class NativeConverter {
    static {
        System.loadLibrary("pqhdr");
    }

    static final class Settings {
        final float exposure, headroom;
        final int white, knee, saturation, quality, gainScale, decodeThreads;
        final boolean chroma422;

        Settings(float exposure, int white, int knee, float headroom, int saturation,
                 int quality, int gainScale, boolean chroma422, int decodeThreads) {
            this.exposure = exposure;
            this.white = white;
            this.knee = knee;
            this.headroom = headroom;
            this.saturation = saturation;
            this.quality = quality;
            this.gainScale = gainScale;
            this.chroma422 = chroma422;
            this.decodeThreads = decodeThreads;
        }
    }

    static void render(File input, File output, boolean preview, Settings s) throws IOException {
        convert(input.getAbsolutePath(), output.getAbsolutePath(), preview,
                s.exposure, s.white, s.knee, s.headroom, s.saturation, s.quality, s.gainScale, s.chroma422, s.decodeThreads);
    }

    private static native void convert(String input, String output, boolean preview,
                                       float exposure, int white, int knee, float headroom, int saturation,
                                       int quality, int gainScale, boolean chroma422, int decodeThreads)
            throws IOException;

    private NativeConverter() {}
}

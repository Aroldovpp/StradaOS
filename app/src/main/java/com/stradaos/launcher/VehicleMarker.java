package com.stradaos.launcher;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;

import java.io.File;
import java.io.FileOutputStream;

/**
 * CR-V: marcador del vehículo en el mapa: la flecha de siempre o un PNG propio (p. ej. un carro visto desde arriba,
 * con fondo transparente y la trompa hacia ARRIBA). Va centrado en la posición GPS y gira con el rumbo.
 * Ajustes → Mapa y clima → «Marcador del vehículo». El archivo y el tamaño viajan en la copia de seguridad.
 * Si el archivo falta o no se puede leer, se usa la flecha.
 */
final class VehicleMarker {
    private VehicleMarker() { }

    static final String FILE = "marker_custom.png";
    static final int MAX = 256;                       // lado máximo guardado (nítido y liviano)
    static final float[] SIZES = {0.75f, 1f, 1.35f, 1.75f};

    static volatile Bitmap bmp;                       // null = flecha
    static volatile float size = 1f;

    static File file(Context c) { return new File(c.getFilesDir(), FILE); }

    /** Lee la elección y el archivo (al arrancar, después de restaurar y al cambiar el ajuste). */
    static void load(Context c) {
        SharedPreferences p = c.getSharedPreferences("launcher", 0);
        size = p.getFloat("marker_size", 1f);
        if (!"png".equals(p.getString("marker_mode", "arrow"))) { bmp = null; return; }
        try {
            File f = file(c);
            Bitmap b = f.isFile() ? BitmapFactory.decodeFile(f.getAbsolutePath()) : null;
            bmp = b != null && b.getWidth() > 0 && b.getHeight() > 0 ? b : null;
        } catch (Throwable e) { bmp = null; }
        if (bmp == null) Guard.log("Marcador: no hay PNG válido, se usa la flecha");
    }

    /** Guarda la imagen elegida (achicada a MAX, en PNG para conservar la transparencia). */
    static boolean save(Context c, Bitmap src) {
        if (src == null) return false;
        try {
            float k = Math.min(1f, MAX / (float) Math.max(src.getWidth(), src.getHeight()));
            Bitmap b = k < 1f ? Bitmap.createScaledBitmap(src, Math.max(1, Math.round(src.getWidth() * k)), Math.max(1, Math.round(src.getHeight() * k)), true) : src;
            FileOutputStream out = new FileOutputStream(file(c));
            boolean ok;
            try { ok = b.compress(Bitmap.CompressFormat.PNG, 100, out); } finally { out.close(); }
            if (b != src) b.recycle();
            return ok;
        } catch (Throwable e) { Guard.log("Marcador: no se pudo guardar: " + e); return false; }
    }

    /** ¿Tiene píxeles transparentes? (si no, se avisa: se verá el recuadro del fondo). */
    static boolean hasTransparency(Bitmap b) {
        if (b == null || !b.hasAlpha()) return false;
        int w = b.getWidth(), h = b.getHeight();
        int[] px = {b.getPixel(0, 0), b.getPixel(w - 1, 0), b.getPixel(0, h - 1), b.getPixel(w - 1, h - 1), b.getPixel(w / 2, 0)};
        for (int p : px) if ((p >>> 24) < 128) return true;
        return false;
    }
}

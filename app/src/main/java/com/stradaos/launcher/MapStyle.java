package com.stradaos.launcher;

import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;

/**
 * 2.50 (#100): estilos de mapa propios, dibujados por StradaOS (sin CARTO, Esri ni licencias de terceros).
 * Se elige uno para el día (mapa claro) y otro para la noche (mapa oscuro); el «Modo del mapa» decide cuál se ve.
 * En el mapa sin conexión (.map) el estilo es completo (paleta propia en OfflineMap.palette); en las teselas de
 * internet solo se aplica un filtro de color al mostrarlas (se guardan originales en disco).
 * Clásico = el de siempre, de fábrica: con él nada cambia.
 */
final class MapStyle {
    private MapStyle() { }

    static final int CLASSIC = 0, CLEAN = 1, MIDNIGHT = 2, CONTRAST = 3;

    /** Opciones de cada lista (código del estilo) y sus nombres. */
    static final int[] DAY = {CLASSIC, CLEAN, CONTRAST};
    static final int[] NIGHT = {CLASSIC, MIDNIGHT, CONTRAST};
    static final String[] DAY_NAMES = {"Clásico", "Limpio", "Contraste"};
    static final String[] NIGHT_NAMES = {"Clásico", "Medianoche", "Contraste"};

    static int day(SharedPreferences p) { return valid(p.getInt("map_style_day", CLASSIC), DAY); }
    static int night(SharedPreferences p) {
        if (navyOn(p)) return MIDNIGHT;   // CR-V: «Azul noche» usa la ranura de Medianoche con su propio color
        return valid(p.getInt("map_style_night", CLASSIC), NIGHT);
    }

    // ── CR-V: «Azul noche», idea de Apple Maps: base azul marino, autopistas cálidas, parques y agua que se distinguen,
    //    ruta cian. Ajustes → Mapa y clima → «Mapa azul noche» (de fábrica sí). ──
    static volatile boolean NAVY = true;
    static boolean navyOn(SharedPreferences p) { NAVY = p.getBoolean("map_navy", true); return NAVY; }
    static boolean navyNow() { return NAVY && now() == MIDNIGHT; }
    static final int NAVY_ROUTE = 0xFF22D3EE, NAVY_ROUTE_EDGE = 0xFF0E5566;

    private static int valid(int v, int[] opts) {
        for (int o : opts) if (o == v) return v;
        return CLASSIC;
    }

    static int index(int v, int[] opts) {
        for (int i = 0; i < opts.length; i++) if (opts[i] == v) return i;
        return 0;
    }

    /** Estilo que se ve ahora (lo fija Main.applyTheme según el modo del mapa). */
    static int now() { return Main.MAP_STYLE & 3; }

    static boolean contrast() { return now() == CONTRAST; }

    /** Fondo del mapa mientras cargan las teselas (y el degradado del horizonte en 3D). */
    static int background(boolean light) {
        switch (now()) {
            case CLEAN: return 0xFFF4F4F2;
            case MIDNIGHT: return NAVY ? 0xFF101622 : 0xFF111214;
            case CONTRAST: return light ? 0xFFF0EEEA : 0xFF0C0E12;
            default: return light ? 0xFFE8EBF0 : 0xFF15171C;
        }
    }

    // ── teselas de internet ──

    /** Saturación (0 = gris, 1 = igual) por luminancia, como ColorMatrix.setSaturation. */
    private static ColorMatrix sat(float v) {
        ColorMatrix m = new ColorMatrix();
        m.setSaturation(v);
        return m;
    }

    /** out = k·c + off en los tres canales (el canal azul con un toque más en «tintB»). */
    private static ColorMatrix lin(float k, float off, float tintB) {
        return new ColorMatrix(new float[]{
                k, 0, 0, 0, off, 0, k, 0, 0, off, 0, 0, k, 0, off + tintB, 0, 0, 0, 1, 0});
    }

    /** Invertir y girar el tono 180° (el agua sigue azul y los parques verdes): el «modo noche» de siempre. */
    private static ColorMatrix nightBase() {
        ColorMatrix m = new ColorMatrix(new float[]{
                -1, 0, 0, 0, 255, 0, -1, 0, 0, 255, 0, 0, -1, 0, 255, 0, 0, 0, 1, 0});
        m.postConcat(new ColorMatrix(new float[]{
                -0.574f, 1.43f, 0.144f, 0, 0,
                0.426f, 0.43f, 0.144f, 0, 0,
                0.426f, 1.43f, -0.856f, 0, 0,
                0, 0, 0, 1, 0}));
        return m;
    }

    /**
     * Filtro para una tesela de internet (OSM y parecidas) en el estilo y modo de ahora. null = se muestra tal cual
     * (Clásico de día). Brillo 0 bajo, 1 medio, 2 alto (solo en el mapa oscuro).
     */
    static ColorMatrix filter(boolean light, int bright) {
        int st = now();
        if (light) {
            if (st == CLEAN) {
                // casi sin color, más claro y suave (idea de Positron): los grises del texto se aclaran un poco
                ColorMatrix m = sat(0.16f);
                m.postConcat(lin(0.84f, 38f, 0f));
                return m;
            }
            if (st == CONTRAST) {
                // más color y contraste con el centro alto (los mapas OSM son claros): el fondo queda blanco y las
                // calles, sus bordes y los nombres se oscurecen; se lee mejor en pantallas baratas
                ColorMatrix m = sat(1.25f);
                m.postConcat(lin(1.45f, -90f, 0f));
                return m;
            }
            return null;
        }
        float lift = bright <= 0 ? 14 : bright == 1 ? 40 : 64;
        if (st == MIDNIGHT && NAVY) {
            // CR-V azul noche: lo de siempre invertido, con algo de color (autopistas cálidas, parques verdes, agua azul),
            // oscurecido y llevado hacia el azul marino; las calles quedan gris azulado y los nombres claros
            ColorMatrix m = nightBase();
            m.postConcat(sat(0.42f));
            m.postConcat(new ColorMatrix(new float[]{
                    0.70f, 0, 0, 0, lift * 0.35f + 2f,
                    0, 0.74f, 0, 0, lift * 0.35f + 8f,
                    0, 0, 0.86f, 0, lift * 0.35f + 22f,
                    0, 0, 0, 1, 0}));
            return m;
        }
        if (st == MIDNIGHT) {
            // casi negro y sin color (idea de Dark Matter): bordes y nombres grises, sin brillos
            ColorMatrix m = nightBase();
            m.postConcat(sat(0.08f));
            m.postConcat(lin(0.62f, lift * 0.45f + 6f, 0f));
            return m;
        }
        ColorMatrix m = nightBase();
        if (st == CONTRAST) {
            // menos color que el oscuro de siempre (los parques y las vías salían chillones) y más contraste
            m.postConcat(sat(0.55f));
            m.postConcat(lin(1.5f, -18f + lift * 0.55f, 2f));
            return m;
        }
        float k = bright <= 0 ? 0.85f : bright == 1 ? 0.80f : 0.78f;
        m.postConcat(new ColorMatrix(new float[]{
                k, 0, 0, 0, lift, 0, k, 0, 0, lift, 0, 0, k * 1.05f, 0, lift + 4, 0, 0, 0, 1, 0}));
        return m;
    }

    /** Aplica el filtro a una tesela (recicla la original). Sin filtro devuelve la misma. */
    static Bitmap apply(Bitmap src, boolean light, int bright) {
        ColorMatrix m = filter(light, bright);
        if (m == null || src == null) return src;
        Bitmap out = Bitmap.createBitmap(src.getWidth(), src.getHeight(), Bitmap.Config.ARGB_8888);
        Paint pt = new Paint(Paint.FILTER_BITMAP_FLAG);
        pt.setColorFilter(new ColorMatrixColorFilter(m));
        new Canvas(out).drawBitmap(src, 0, 0, pt);
        src.recycle();
        return out;
    }

    // ── lo que va encima del mapa (píldora del nombre, globitos, botones, ruta) ──

    /** Borde de la píldora y los globitos: en Contraste, más marcado. */
    static int labelEdge(boolean light) {
        if (contrast()) return light ? 0x8C000000 : 0x99FFFFFF;
        return light ? 0x22000000 : 0x33FFFFFF;
    }

    /** Fondo de la píldora y los botones del mapa. */
    static int panel(boolean light) {
        switch (now()) {
            case MIDNIGHT: return NAVY ? 0xEB141B27 : 0xEB18191C;
            case CONTRAST: return light ? 0xFFFFFFFF : 0xF5000000;
            default: return light ? 0xF2FFFFFF : 0xEB1C1E23;
        }
    }

    /** Ancho de la ruta y su borde (×). */
    static float routeK() { return contrast() ? 1.25f : 1f; }

    /** Borde oscuro de la ruta. */
    static int routeEdge(boolean light) {
        if (!light && navyNow()) return NAVY_ROUTE_EDGE;
        if (contrast()) return light ? 0xAA000000 : 0xFF000000;
        if (now() == CLEAN) return 0x55000000;
        return light ? 0x66000000 : 0xCC0D0E11;
    }

    static String name(int st) {
        return st == CLEAN ? "Limpio" : st == MIDNIGHT ? (NAVY ? "Azul noche" : "Medianoche") : st == CONTRAST ? "Contraste" : "Clásico";
    }
}

package app.braindump;

import android.content.Context;
import android.media.AudioFormat;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;

import org.json.JSONException;
import org.json.JSONObject;
import org.vosk.Model;
import org.vosk.Recognizer;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/** Offline-Mitschrift mit Vosk: live beim Aufnehmen oder nachträglich aus einer Audiodatei. */
final class Transcriber {
    private Transcriber() {}

    static final int RATE = 16000;

    interface Progress { void on(int percent); }

    /** Text eines Vosk-Ergebnisses ({"text": "…"} bzw. {"partial": "…"}). */
    static String text(String json, String field) {
        try {
            return new JSONObject(json == null ? "{}" : json).optString(field, "").trim();
        } catch (JSONException e) {
            return "";
        }
    }

    /** Hängt ein erkanntes Stück als Satz an (Vosk liefert weder Großschreibung noch Satzzeichen). */
    static void append(StringBuilder sb, String seg) {
        if (seg == null) return;
        String s = seg.trim();
        if (s.isEmpty()) return;
        s = Character.toUpperCase(s.charAt(0)) + s.substring(1);
        if (sb.length() > 0) sb.append(' ');
        sb.append(s).append('.');
    }

    /** Freie Spracherkennung, Stück für Stück gefüttert (16 kHz, mono, 16 bit). */
    static final class Live implements AutoCloseable {
        private final Recognizer r;
        final StringBuilder out = new StringBuilder();

        Live(Model m) throws IOException { r = new Recognizer(m, RATE); }

        /** @return true, wenn ein Stück fertig erkannt wurde */
        boolean feed(short[] pcm, int n) {
            if (n <= 0) return false;
            if (r.acceptWaveForm(pcm, n)) {
                append(out, text(r.getResult(), "text"));
                return true;
            }
            return false;
        }

        String partial() { return text(r.getPartialResult(), "partial"); }

        String finish() {
            append(out, text(r.getFinalResult(), "text"));
            return out.toString();
        }

        @Override
        public void close() { r.close(); }
    }

    // ================================================================= Nachträglich aus einer Datei

    /** Schreibt eine gespeicherte Audiodatei (ref "m:<name>") offline mit. */
    static String file(Context c, String ref, Progress pg, AtomicBoolean cancel) throws Exception {
        String name = ref != null && ref.startsWith("m:") ? ref.substring(2) : "";
        if (!Store.safeName(name)) throw new Claude.Failure("error", "Audio nicht gefunden.");
        File f = new File(Store.dir(c, "media"), name);
        if (!f.isFile()) throw new Claude.Failure("error", "Audio nicht gefunden.");
        pg.on(0);
        Model m = Asr.model(c);
        MediaExtractor ex = new MediaExtractor();
        MediaCodec dec = null;
        try (Live live = new Live(m)) {
            ex.setDataSource(f.getPath());
            int track = -1;
            MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat tf = ex.getTrackFormat(i);
                String mime = tf.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = tf; break; }
            }
            if (fmt == null) throw new Claude.Failure("error", "In der Datei ist keine Tonspur.");
            ex.selectTrack(track);
            long durUs = fmt.containsKey(MediaFormat.KEY_DURATION) ? fmt.getLong(MediaFormat.KEY_DURATION) : 0;
            dec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME));
            dec.configure(fmt, null, null, 0);
            dec.start();
            int rate = fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE) : RATE;
            int ch = fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : 1;
            int enc = AudioFormat.ENCODING_PCM_16BIT;
            Resampler rs = new Resampler(rate, RATE);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inEos = false;
            int lastPct = -1, idle = 0;
            while (true) {
                if (cancel.get()) throw new Claude.Failure("cancelled", "Abgebrochen.");
                if (!inEos) {
                    int ii = dec.dequeueInputBuffer(10000);
                    if (ii >= 0) {
                        ByteBuffer b = dec.getInputBuffer(ii);
                        int n = b == null ? -1 : ex.readSampleData(b, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inEos = true;
                        } else {
                            dec.queueInputBuffer(ii, 0, n, Math.max(0, ex.getSampleTime()), 0);
                            ex.advance();
                        }
                    }
                }
                int oi = dec.dequeueOutputBuffer(info, 10000);
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    rate = of.containsKey(MediaFormat.KEY_SAMPLE_RATE) ? of.getInteger(MediaFormat.KEY_SAMPLE_RATE) : rate;
                    ch = of.containsKey(MediaFormat.KEY_CHANNEL_COUNT) ? of.getInteger(MediaFormat.KEY_CHANNEL_COUNT) : ch;
                    enc = of.containsKey(MediaFormat.KEY_PCM_ENCODING) ? of.getInteger(MediaFormat.KEY_PCM_ENCODING) : AudioFormat.ENCODING_PCM_16BIT;
                    rs = new Resampler(rate, RATE);
                } else if (oi >= 0) {
                    idle = 0;
                    ByteBuffer ob = dec.getOutputBuffer(oi);
                    if (ob != null && info.size > 0) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        short[] s16 = rs.process(mono(ob.slice().order(ByteOrder.nativeOrder()), ch, enc));
                        live.feed(s16, s16.length);
                    }
                    dec.releaseOutputBuffer(oi, false);
                    if (durUs > 0) {
                        int pct = (int) Math.min(99, info.presentationTimeUs * 100 / durUs);
                        if (pct >= lastPct + 5) { lastPct = pct; pg.on(pct); }
                    }
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                } else if (inEos && ++idle > 300) {
                    break; // Decoder liefert nichts mehr (3 s): mit dem bisherigen Text aufhören
                }
            }
            String t = live.finish();
            pg.on(100);
            return t;
        } finally {
            if (dec != null) {
                try { dec.stop(); } catch (RuntimeException ignored) {}
                dec.release();
            }
            ex.release();
        }
    }

    /** PCM (16 bit oder float, n Kanäle) → mono 16 bit. */
    private static short[] mono(ByteBuffer b, int ch, int enc) {
        ch = Math.max(1, ch);
        if (enc == AudioFormat.ENCODING_PCM_FLOAT) {
            FloatBuffer fb = b.asFloatBuffer();
            int frames = fb.remaining() / ch;
            short[] out = new short[frames];
            for (int i = 0; i < frames; i++) {
                float s = 0;
                for (int k = 0; k < ch; k++) s += fb.get(i * ch + k);
                out[i] = (short) Math.max(-32768, Math.min(32767, Math.round(s / ch * 32767f)));
            }
            return out;
        }
        ShortBuffer sb = b.asShortBuffer();
        int frames = sb.remaining() / ch;
        short[] out = new short[frames];
        for (int i = 0; i < frames; i++) {
            int s = 0;
            for (int k = 0; k < ch; k++) s += sb.get(i * ch + k);
            out[i] = (short) (s / ch);
        }
        return out;
    }

    /** Einfache lineare Umrechnung der Abtastrate, über Stückgrenzen hinweg. */
    static final class Resampler {
        private final double step;
        private double pos;      // Position relativ zum aktuellen Stück
        private short last;      // letzter Wert des vorigen Stücks
        private final boolean same;

        Resampler(int from, int to) {
            step = from / (double) to;
            same = from == to;
        }

        short[] process(short[] in) {
            if (same || in.length == 0) return in;
            int n = (int) Math.max(0, Math.ceil((in.length - pos) / step));
            short[] out = new short[n];
            int k = 0;
            double p = pos;
            while (p < in.length && k < n) {
                int i = (int) Math.floor(p);
                double fr = p - i;
                short a = i < 0 ? last : in[i];
                short b = i + 1 < in.length ? in[i + 1] : in[in.length - 1];
                out[k++] = (short) Math.round(a + (b - a) * fr);
                p += step;
            }
            pos = p - in.length;
            last = in[in.length - 1];
            if (k < n) {
                short[] t = new short[k];
                System.arraycopy(out, 0, t, 0, k);
                return t;
            }
            return out;
        }
    }
}

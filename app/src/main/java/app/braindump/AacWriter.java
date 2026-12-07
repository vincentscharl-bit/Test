package app.braindump;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** Schreibt 16-kHz-Mono-PCM als AAC in eine .m4a-Datei (Fallback: WAV). */
abstract class AacWriter {
    abstract void write(short[] pcm, int n) throws IOException;

    /** Schließt die Datei ab. @return false, wenn nichts Brauchbares geschrieben wurde */
    abstract boolean finish();

    abstract String ext();

    static AacWriter open(File base, int rate) {
        try {
            return new Aac(new File(base.getPath() + ".m4a"), rate);
        } catch (IOException | RuntimeException e) {
            try {
                return new Wav(new File(base.getPath() + ".wav"), rate);
            } catch (IOException e2) {
                return null;
            }
        }
    }

    /** AAC-LC über MediaCodec + MediaMuxer (ca. 240 KB pro Minute). */
    private static final class Aac extends AacWriter {
        private final MediaCodec codec;
        private final MediaMuxer muxer;
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final int rate;
        private int track = -1;
        private boolean started, failed;
        private long samples;

        Aac(File out, int rate) throws IOException {
            this.rate = rate;
            MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, 1);
            f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            f.setInteger(MediaFormat.KEY_BIT_RATE, 32000);
            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            try {
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                c.start();
            } catch (RuntimeException e) {
                c.release();
                throw e;
            }
            codec = c;
            try {
                muxer = new MediaMuxer(out.getPath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            } catch (IOException | RuntimeException e) {
                codec.stop();
                codec.release();
                throw e;
            }
            this.out = out;
        }

        private final File out;

        @Override
        String ext() { return "m4a"; }

        @Override
        void write(short[] pcm, int n) throws IOException {
            if (failed) return;
            try {
                int off = 0;
                while (off < n) {
                    int idx = codec.dequeueInputBuffer(10000);
                    if (idx < 0) { drain(false); continue; }
                    ByteBuffer b = codec.getInputBuffer(idx);
                    if (b == null) continue;
                    b.clear();
                    int cnt = Math.min(n - off, b.remaining() / 2);
                    b.order(ByteOrder.nativeOrder()).asShortBuffer().put(pcm, off, cnt);
                    codec.queueInputBuffer(idx, 0, cnt * 2, samples * 1_000_000L / rate, 0);
                    samples += cnt;
                    off += cnt;
                    drain(false);
                }
            } catch (RuntimeException e) {
                failed = true;
                throw new IOException(e);
            }
        }

        private void drain(boolean eos) {
            int idle = 0;
            while (true) {
                int o = codec.dequeueOutputBuffer(info, eos ? 10000 : 0);
                if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!eos || ++idle > 200) return;
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    if (!started) {
                        track = muxer.addTrack(codec.getOutputFormat());
                        muxer.start();
                        started = true;
                    }
                } else if (o >= 0) {
                    ByteBuffer ob = codec.getOutputBuffer(o);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) info.size = 0;
                    if (ob != null && info.size > 0 && started) {
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        muxer.writeSampleData(track, ob, info);
                    }
                    codec.releaseOutputBuffer(o, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                }
            }
        }

        @Override
        boolean finish() {
            boolean ok = false;
            try {
                if (!failed) {
                    int idx = codec.dequeueInputBuffer(100000);
                    if (idx >= 0) codec.queueInputBuffer(idx, 0, 0, samples * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    drain(true);
                }
                if (started) { muxer.stop(); ok = samples > rate / 2; }
            } catch (RuntimeException ignored) {
            }
            try { codec.stop(); } catch (RuntimeException ignored) {}
            codec.release();
            try { muxer.release(); } catch (RuntimeException ignored) {}
            if (!ok) out.delete();
            return ok;
        }
    }

    /** Unkomprimiert, falls das Gerät kein AAC kodieren kann (ca. 1,9 MB pro Minute). */
    private static final class Wav extends AacWriter {
        private final File out;
        private final FileOutputStream fo;
        private final int rate;
        private long bytes;
        private final byte[] buf = new byte[8192];

        Wav(File out, int rate) throws IOException {
            this.out = out;
            this.rate = rate;
            fo = new FileOutputStream(out);
            fo.write(new byte[44]); // Kopf wird am Ende geschrieben
        }

        @Override
        String ext() { return "wav"; }

        @Override
        void write(short[] pcm, int n) throws IOException {
            int i = 0;
            while (i < n) {
                int k = 0;
                for (; i < n && k + 1 < buf.length; i++) {
                    buf[k++] = (byte) pcm[i];
                    buf[k++] = (byte) (pcm[i] >> 8);
                }
                fo.write(buf, 0, k);
                bytes += k;
            }
        }

        @Override
        boolean finish() {
            try {
                fo.getFD().sync();
                fo.close();
                try (RandomAccessFile r = new RandomAccessFile(out, "rw")) {
                    ByteBuffer h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
                    h.put(new byte[]{'R', 'I', 'F', 'F'}).putInt((int) (36 + bytes)).put(new byte[]{'W', 'A', 'V', 'E'})
                        .put(new byte[]{'f', 'm', 't', ' '}).putInt(16).putShort((short) 1).putShort((short) 1)
                        .putInt(rate).putInt(rate * 2).putShort((short) 2).putShort((short) 16)
                        .put(new byte[]{'d', 'a', 't', 'a'}).putInt((int) bytes);
                    r.seek(0);
                    r.write(h.array());
                }
                if (bytes > rate) return true;
            } catch (IOException ignored) {
            }
            out.delete();
            return false;
        }
    }
}

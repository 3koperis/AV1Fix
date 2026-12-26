package app.av1fix;

import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.io.File;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;

/**
 * On-device AV1 -> H.264 transcoder built on MediaCodec (hardware decode -> encoder input Surface)
 * with audio passthrough and MediaMuxer output. Several engine variants exist so each iteration can
 * be benchmarked against the previous one on the same device.
 */
public final class Engine {
    public static final String LTAG = "AV1Fix";

    public static class Cfg {
        public String name;
        public boolean async;          // MediaCodec async callbacks instead of two blocking threads
        public String decoderName;     // null -> system default for the mime
        public String encoderName;     // null -> system default video/avc encoder
        public int maxBFrames = -1;    // -1 unset, 0 = no B-frames
        public int iFrameInterval = 2;
        public float bitrateScale = 1.6f;
        public int profile = -1;       // MediaCodecInfo.CodecProfileLevel.AVCProfile*
        public boolean copyAudio = true;
        public String audioMode = "copy";      // "copy" = AAC passthrough, "aacl" = decode + AAC-LC re-encode
        public int level = -1;                 // MediaCodecInfo.CodecProfileLevel.AVCLevel*
        public int operatingRate = 0;          // fps hint for codec resources (0 = unset)
        public boolean orEnc = true;           // apply operating-rate/priority to the encoder
        public boolean orDec = true;           // apply operating-rate/priority to the decoder
        public boolean forceTranscode = false; // transcode even when source is already H.264

        public Cfg(String n) { name = n; }
    }

    public static class Res {
        public String variant = "";
        public String mode = "transcode";
        public long totalMs, setupMs, videoMs, audioMs;
        public int frames;
        public double videoSec;
        public long outBytes;
        public String dec = "", enc = "", note = "";

        public double fps() { return totalMs > 0 ? frames * 1000.0 / totalMs : 0; }
        public double speed() { return totalMs > 0 ? videoSec * 1000.0 / totalMs : 0; }

        public String shortLine() {
            return String.format(Locale.US,
                    "%s %s | %d ms (setup %d, video %d, audio %d) | %d f, %.2f s | %.1f fps | %.2fx rt | %.2f MB | dec=%s enc=%s | %s",
                    variant, mode, totalMs, setupMs, videoMs, audioMs, frames, videoSec,
                    fps(), speed(), outBytes / 1048576.0, dec, enc, note);
        }

        public String csv(String app, String model, String label, int run) {
            return String.format(Locale.US, "%s,%s,%s,%s,%d,%s,%s,%d,%d,%d,%d,%d,%.3f,%.2f,%.3f,%d,%s,%s,%s",
                    new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).format(new Date()),
                    model, app, variant, run, label, mode, totalMs, setupMs, videoMs, audioMs,
                    frames, videoSec, fps(), speed(), outBytes, dec, enc, clean(note));
        }

        static String clean(String s) { return s == null ? "" : s.replace(",", ";").replace("\n", " "); }
    }

    public static final String CSV_HEADER =
            "ts,model,app,variant,run,src,mode,total_ms,setup_ms,video_ms,audio_ms,frames,video_sec,fps,speed_x,out_bytes,dec,enc,note";

    // ------------------------------------------------------------------ variants


    /** Prefer the legacy OMX Exynos AVC encoder: measured ~14% faster than c2.exynos.h264.encoder on Exynos 2100. */
    public static String preferredEncoder() {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder() && ci.isHardwareAccelerated() && "OMX.Exynos.AVC.Encoder".equals(ci.getName())) {
                    return ci.getName();
                }
            }
        } catch (Throwable ignored) { }
        return findHw("video/avc", true);
    }

    /** Config used for user-facing conversions. */
    public static Cfg best() {
        Cfg c = new Cfg("best");
        String hwDec = findHw("video/av01", false);
        c.decoderName = hwDec;
        c.encoderName = preferredEncoder();
        c.maxBFrames = 0;
        c.async = true;
        c.audioMode = "aacl";
        c.operatingRate = 480;
        return c;
    }

    public static String findHw(String mime, boolean encoder) {
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.ALL_CODECS);
            for (MediaCodecInfo ci : list.getCodecInfos()) {
                if (ci.isEncoder() != encoder) continue;
                if (!ci.isHardwareAccelerated()) continue;
                for (String t : ci.getSupportedTypes()) {
                    if (t.equalsIgnoreCase(mime)) return ci.getName();
                }
            }
        } catch (Throwable t) { Log.w(LTAG, "findHw", t); }
        return null;
    }


    // ------------------------------------------------------------------ mux helper

    static final class Mux {
        final String path;
        final int rotation;
        final MediaFormat audioFmt;
        MediaMuxer muxer;
        int vTrack = -1, aTrack = -1;
        boolean started;
        long bytes = 0;

        Mux(String path, int rotation, MediaFormat audioFmt) {
            this.path = path; this.rotation = rotation; this.audioFmt = audioFmt;
        }

        void startWithVideo(MediaFormat vf) throws java.io.IOException {
            if (started) return;
            muxer = new MediaMuxer(path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation != 0) muxer.setOrientationHint(rotation);
            vTrack = muxer.addTrack(vf);
            if (audioFmt != null) aTrack = muxer.addTrack(audioFmt);
            muxer.start();
            started = true;
        }

        void writeVideo(ByteBuffer buf, MediaCodec.BufferInfo bi) {
            buf.position(bi.offset);
            buf.limit(bi.offset + bi.size);
            muxer.writeSampleData(vTrack, buf, bi);
            bytes += bi.size;
        }

        void writeAudio(ByteBuffer buf, MediaCodec.BufferInfo bi) {
            buf.position(bi.offset);
            buf.limit(bi.offset + bi.size);
            muxer.writeSampleData(aTrack, buf, bi);
            bytes += bi.size;
        }

        void finish() {
            if (muxer != null) {
                try { if (started) muxer.stop(); } finally { muxer.release(); }
                muxer = null;
                started = false;
            }
        }
    }

    // ------------------------------------------------------------------ convert

    public static Res convert(Context ctx, Uri uri, File outFile, Cfg cfg) throws Exception {
        Res r = new Res();
        r.variant = cfg.name;
        long t0 = SystemClock.elapsedRealtime();

        MediaExtractor vex = new MediaExtractor();
        vex.setDataSource(ctx, uri, null);
        int vTrack = -1;
        MediaFormat vFmt = null;
        for (int i = 0; i < vex.getTrackCount(); i++) {
            MediaFormat f = vex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("video/") && vTrack < 0) { vTrack = i; vFmt = f; }
        }
        if (vTrack < 0 || vFmt == null) throw new IllegalStateException("no video track");
        String vMime = vFmt.getString(MediaFormat.KEY_MIME);

        MediaExtractor aex = new MediaExtractor();
        aex.setDataSource(ctx, uri, null);
        int aTrack = -1;
        MediaFormat aFmt = null;
        for (int i = 0; i < aex.getTrackCount(); i++) {
            MediaFormat f = aex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("audio/") && aTrack < 0) { aTrack = i; aFmt = f; }
        }
        if (aFmt != null) {
            String am = aFmt.getString(MediaFormat.KEY_MIME);
            if (!cfg.copyAudio || !"audio/mp4a-latm".equals(am)) {
                r.note += "audio=skip(" + am + ") ";
                aFmt = null;
            }
        } else {
            r.note += "audio=none ";
        }

        int rotation = 0;
        try {
            if (vFmt.containsKey(MediaFormat.KEY_ROTATION)) rotation = vFmt.getInteger(MediaFormat.KEY_ROTATION);
        } catch (Throwable ignored) { }

        double durSec = 0;
        try {
            if (vFmt.containsKey(MediaFormat.KEY_DURATION)) durSec = vFmt.getLong(MediaFormat.KEY_DURATION) / 1e6;
        } catch (Throwable ignored) { }

        if ("video/avc".equals(vMime) && !cfg.forceTranscode) {
            r = remux(ctx, uri, outFile, rotation, r, t0);
            r.variant = cfg.name;
            return r;
        }
        r.note = "src=" + vMime + " " + r.note;

        AudioJob ajob = null;
        if (aFmt != null && "aacl".equals(cfg.audioMode)) {
            long ta0 = SystemClock.elapsedRealtime();
            try {
                long tw0 = SystemClock.elapsedRealtime();
                AudioJob j = startAudioAacLc(aex, aTrack, aFmt);
                MediaFormat af = j.awaitFormat(4000);
                Log.i(LTAG, "AACL_WAIT " + (SystemClock.elapsedRealtime() - tw0) + "ms");
                if (af == null) {
                    Throwable t = j.err.get();
                    Log.w(LTAG, "aacl setup failed; fallback to copy: " + t);
                    r.note += "aacl_fail(" + t + ") ";
                    j.abort();
                } else {
                    ajob = j;
                    r.note += "audio=aacl(" + af.getInteger(MediaFormat.KEY_SAMPLE_RATE) + "/"
                            + af.getInteger(MediaFormat.KEY_CHANNEL_COUNT) + ") ";
                }
            } catch (Throwable t) {
                Log.w(LTAG, "aacl start failed; fallback to copy", t);
                r.note += "aacl_fail(" + t + ") ";
            }
            r.audioMs = SystemClock.elapsedRealtime() - ta0;
        }

        MediaFormat ef = videoEncoderFormat(vFmt, cfg);

        MediaCodec enc = cfg.encoderName != null ? MediaCodec.createByCodecName(cfg.encoderName) : MediaCodec.createEncoderByType("video/avc");
        MediaCodec dec = cfg.decoderName != null ? MediaCodec.createByCodecName(cfg.decoderName) : MediaCodec.createDecoderByType(vMime);
        r.enc = enc.getName();
        r.dec = dec.getName();
        vex.selectTrack(vTrack);

        final Mux mux = new Mux(outFile.getAbsolutePath(), rotation, ajob != null ? ajob.pack.outFmt : aFmt);
        int[] frameBox = {0};
        long[] lastPtsBox = {0};

        MediaFormat decFmt = vFmt;
        if (cfg.operatingRate > 0 && cfg.orDec) {
            try {
                decFmt = new MediaFormat(vFmt);
                decFmt.setInteger(MediaFormat.KEY_OPERATING_RATE, cfg.operatingRate);
                decFmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
            } catch (Throwable ignored) { decFmt = vFmt; }
        }
        long ts0 = SystemClock.elapsedRealtime();
        if (!cfg.async) {
            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface encSurf = enc.createInputSurface();
            enc.start();
            long ts1 = SystemClock.elapsedRealtime();
            dec.configure(decFmt, encSurf, null, 0);
            dec.start();
            r.setupMs = SystemClock.elapsedRealtime() - t0;
            Log.i(LTAG, "SETUP enc=" + (ts1 - ts0) + "ms dec=" + (SystemClock.elapsedRealtime() - ts1) + "ms");
            long tv = SystemClock.elapsedRealtime();
            runSync(vex, dec, enc, mux, r, frameBox, lastPtsBox, 0);
            r.videoMs = SystemClock.elapsedRealtime() - tv;
        } else {
            HandlerThread htd = new HandlerThread("dec-cb");
            HandlerThread hte = new HandlerThread("enc-cb");
            htd.start(); hte.start();
            final AtomicReference<Throwable> err = new AtomicReference<>();
            final CountDownLatch done = new CountDownLatch(1);
            final boolean[] eosQueued = {false};

            dec.setCallback(new MediaCodec.Callback() {
                @Override public void onInputBufferAvailable(MediaCodec codec, int index) {
                    try {
                        if (eosQueued[0]) return;
                        ByteBuffer ib = codec.getInputBuffer(index);
                        if (ib == null) return;
                        int n = vex.readSampleData(ib, 0);
                        if (n < 0) {
                            codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            eosQueued[0] = true;
                        } else {
                            long pts = vex.getSampleTime();
                            codec.queueInputBuffer(index, 0, n, pts, 0);
                            vex.advance();
                        }
                    } catch (Throwable t) { fail(err, done, t); }
                }
                @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                    try {
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        boolean render = info.size != 0;
                        codec.releaseOutputBuffer(index, render);
                        if (render) {
                            frameBox[0]++;
                            if (info.presentationTimeUs > lastPtsBox[0]) lastPtsBox[0] = info.presentationTimeUs;
                        }
                        if (eos) enc.signalEndOfInputStream();
                    } catch (Throwable t) { fail(err, done, t); }
                }
                @Override public void onError(MediaCodec codec, MediaCodec.CodecException e) { fail(err, done, e); }
                @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) { }
            }, new Handler(htd.getLooper()));

            enc.setCallback(new MediaCodec.Callback() {
                @Override public void onInputBufferAvailable(MediaCodec codec, int index) { }
                @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                    try {
                        ByteBuffer ob = codec.getOutputBuffer(index);
                        if (ob != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            mux.writeVideo(ob, info);
                        }
                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        codec.releaseOutputBuffer(index, false);
                        if (eos) done.countDown();
                    } catch (Throwable t) { fail(err, done, t); }
                }
                @Override public void onError(MediaCodec codec, MediaCodec.CodecException e) { fail(err, done, e); }
                @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                    try { mux.startWithVideo(format); } catch (Throwable t) { fail(err, done, t); }
                }
            }, new Handler(hte.getLooper()));

            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            Surface encSurf = enc.createInputSurface();
            enc.start();
            long ts1 = SystemClock.elapsedRealtime();
            dec.configure(decFmt, encSurf, null, 0);
            dec.start();
            r.setupMs = SystemClock.elapsedRealtime() - t0;
            Log.i(LTAG, "SETUP enc=" + (ts1 - ts0) + "ms dec=" + (SystemClock.elapsedRealtime() - ts1) + "ms");
            long tv = SystemClock.elapsedRealtime();
            boolean finished = done.await(180, java.util.concurrent.TimeUnit.SECONDS);
            r.videoMs = SystemClock.elapsedRealtime() - tv;
            if (!finished) {
                try { mux.finish(); } catch (Throwable ignored) { }
                throw new RuntimeException("async pipeline timeout");
            }
            htd.quitSafely();
            hte.quitSafely();
            Throwable t = err.get();
            if (t != null) {
                try { mux.finish(); } catch (Throwable ignored) { }
                throw new RuntimeException("async pipeline: " + t, t);
            }
            r.frames = frameBox[0];
        }

        r.frames = frameBox[0];
        try { enc.stop(); } catch (Throwable ignored) { }
        try { dec.stop(); } catch (Throwable ignored) { }
        enc.release();
        dec.release();

        long ta = SystemClock.elapsedRealtime();
        if (ajob != null) {
            try {
                AudioPack ap = ajob.finish(20000);
                writePack(ap, mux);
                r.note += "aaclFrames=" + ap.data.size() + " ";
            } catch (Throwable t) {
                Log.w(LTAG, "aacl finish failed", t);
                r.note += "aaclDoneFail(" + t + ") ";
            }
        } else if (aFmt != null) {
            copyAudio(aex, aTrack, mux);
        }
        r.audioMs += SystemClock.elapsedRealtime() - ta;

        if (!mux.started) {
            mux.finish();
            throw new IllegalStateException("encoder produced no output (started=false) " + r.note);
        }
        mux.finish();

        r.outBytes = outFile.length();
        r.totalMs = SystemClock.elapsedRealtime() - t0;
        double lastPtsSec = lastPtsBox[0] / 1e6;
        r.videoSec = durSec > 0 ? durSec : lastPtsSec;
        r.mode = "transcode";
        r.note += " out=" + verifyOut(outFile);
        return r;
    }

    static String verifyOut(File f) {
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat fm = ex.getTrackFormat(i);
                String m = fm.getString(MediaFormat.KEY_MIME);
                if (m != null && m.startsWith("video/")) {
                    long d = fm.containsKey(MediaFormat.KEY_DURATION) ? fm.getLong(MediaFormat.KEY_DURATION) / 1000 : 0;
                    return m + " " + fm.getInteger(MediaFormat.KEY_WIDTH) + "x" + fm.getInteger(MediaFormat.KEY_HEIGHT) + " dur=" + d + "ms";
                }
            }
            return "no-video-track";
        } catch (Throwable t) {
            return "verify-err(" + t + ")";
        } finally {
            try { ex.release(); } catch (Throwable ignored) { }
        }
    }

    static void fail(AtomicReference<Throwable> err, CountDownLatch done, Throwable t) {
        err.compareAndSet(null, t);
        done.countDown();
    }

    static void runSync(MediaExtractor vex, MediaCodec dec, MediaCodec enc, Mux mux, Res r,
                        int[] frameBox, long[] lastPtsBox, long endUs) throws Exception {
        final MediaCodec.BufferInfo dbi = new MediaCodec.BufferInfo();
        final MediaCodec.BufferInfo ebi = new MediaCodec.BufferInfo();
        final AtomicReference<Throwable> err = new AtomicReference<>();

        Thread tEnc = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    while (true) {
                        int idx = enc.dequeueOutputBuffer(ebi, 10000);
                        if (idx >= 0) {
                            ByteBuffer ob = enc.getOutputBuffer(idx);
                            if (ob != null && ebi.size > 0 && (ebi.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                mux.writeVideo(ob, ebi);
                            }
                            boolean eos = (ebi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                            enc.releaseOutputBuffer(idx, false);
                            if (eos) break;
                        } else if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            mux.startWithVideo(enc.getOutputFormat());
                        }
                    }
                } catch (Throwable t) { err.compareAndSet(null, t); }
            }
        }, "enc-drain");
        tEnc.start();

        int frames = 0;
        long lastPts = 0;
        boolean decDone = false;
        boolean inEOS = false;
        while (!decDone) {
            if (err.get() != null) break;
            int inIdx = inEOS ? -1 : dec.dequeueInputBuffer(10000);
            if (inIdx >= 0) {
                ByteBuffer ib = dec.getInputBuffer(inIdx);
                int n = vex.readSampleData(ib, 0);
                long pts = n >= 0 ? vex.getSampleTime() : -1;
                if (n < 0 || (endUs > 0 && pts >= endUs)) {
                    dec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                    inEOS = true;
                } else {
                    dec.queueInputBuffer(inIdx, 0, n, pts, 0);
                    vex.advance();
                }
            }
            int outIdx = dec.dequeueOutputBuffer(dbi, 10000);
            if (outIdx >= 0) {
                boolean eos = (dbi.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                boolean render = dbi.size != 0;
                if (render) {
                    dec.releaseOutputBuffer(outIdx, true);
                    frames++;
                    if (dbi.presentationTimeUs > lastPts) lastPts = dbi.presentationTimeUs;
                } else {
                    dec.releaseOutputBuffer(outIdx, false);
                }
                if (eos) decDone = true;
            } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                MediaFormat of = dec.getOutputFormat();
                int ow = of.containsKey("width") ? of.getInteger("width") : 0;
                int oh = of.containsKey("height") ? of.getInteger("height") : 0;
                if (ow > 0 && oh > 0) r.note += "decOut=" + ow + "x" + oh + " ";
            }
        }
        try { enc.signalEndOfInputStream(); } catch (Throwable t) { err.compareAndSet(null, t); }
        tEnc.join(20000);
        if (tEnc.isAlive()) err.compareAndSet(null, new IllegalStateException("encoder drain timeout"));
        if (err.get() != null) throw new RuntimeException("encoder drain: " + err.get(), err.get());
        frameBox[0] = frames;
        lastPtsBox[0] = lastPts;
    }

    static final class AudioPack {
        MediaFormat outFmt;
        final java.util.List<byte[]> data = new java.util.ArrayList<>();
        final java.util.List<long[]> meta = new java.util.ArrayList<>(); // {ptsUs, flags}
        int sampleRate, channels;
    }

    /**
     * Decode the source audio track and re-encode it as plain AAC-LC (44.1/48 kHz, same channels)
     * because the source audio is often HE-AAC (SBR) and passthrough of that trips strict
     * media validators.
     * The encoded frames are buffered (a few hundred KB) because MediaMuxer needs every track's
     * format before start().
     */
    static final class AudioJob {
        final AudioPack pack = new AudioPack();
        final CountDownLatch fmtLatch = new CountDownLatch(1);
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<Throwable> err = new AtomicReference<>();
        MediaCodec dec, enc;
        HandlerThread htd, hte;
        long t0;

        void fail(Throwable t) {
            err.compareAndSet(null, t);
            fmtLatch.countDown();
            done.countDown();
        }

        MediaFormat awaitFormat(long ms) throws InterruptedException {
            if (!fmtLatch.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS)) return null;
            if (err.get() != null) return null;
            return pack.outFmt;
        }

        AudioPack finish(long ms) throws Exception {
            boolean ok = done.await(ms, java.util.concurrent.TimeUnit.MILLISECONDS);
            String decName = dec != null ? safeName(dec) : "-";
            String encName = enc != null ? safeName(enc) : "-";
            if (htd != null) htd.quitSafely();
            if (hte != null) hte.quitSafely();
            if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); dec = null; }
            if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } enc.release(); enc = null; }
            if (!ok) throw new IllegalStateException("aacl timeout");
            if (err.get() != null) throw new RuntimeException("aacl: " + err.get(), err.get());
            if (pack.outFmt == null) throw new IllegalStateException("aacl: no output format");
            if (pack.data.isEmpty()) throw new IllegalStateException("aacl: no frames");
            Log.i(LTAG, String.format(Locale.US, "AACL dec=%s enc=%s total=%dms frames=%d sr=%d ch=%d",
                    decName, encName, SystemClock.elapsedRealtime() - t0, pack.data.size(), pack.sampleRate, pack.channels));
            return pack;
        }

        void abort() {
            fail(new IllegalStateException("aborted"));
            try {
                if (htd != null) htd.quitSafely();
                if (hte != null) hte.quitSafely();
                if (dec != null) { try { dec.stop(); } catch (Throwable ignored) { } dec.release(); dec = null; }
                if (enc != null) { try { enc.stop(); } catch (Throwable ignored) { } enc.release(); enc = null; }
            } catch (Throwable ignored) { }
        }
    }

    static String safeName(MediaCodec c) {
        try { return c.getName(); } catch (Throwable t) { return "?"; }
    }

    /** Starts the audio decode -> AAC-LC encode asynchronously; call awaitFormat() then finish(). */
    static AudioJob startAudioAacLc(MediaExtractor aex, int aTrack, MediaFormat aFmt) throws Exception {
        final AudioJob job = new AudioJob();
        job.t0 = SystemClock.elapsedRealtime();
        aex.selectTrack(aTrack);
        job.htd = new HandlerThread("aacl-dec");
        job.hte = new HandlerThread("aacl-enc");
        job.htd.start();
        job.hte.start();
        final Handler hDec = new Handler(job.htd.getLooper());
        final Handler hEnc = new Handler(job.hte.getLooper());
        final MediaCodec dec = MediaCodec.createDecoderByType(aFmt.getString(MediaFormat.KEY_MIME));
        job.dec = dec;
        final Object lock = new Object();
        final java.util.ArrayDeque<byte[]> pcmQ = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<Long> pcmPtsQ = new java.util.ArrayDeque<>();
        final java.util.ArrayDeque<Integer> inIdxQ = new java.util.ArrayDeque<>();
        final boolean[] decEosQueued = {false};
        final boolean[] decDone = {false};
        final boolean[] encEosSent = {false};

        final Runnable feed = new Runnable() {
            public void run() {
                MediaCodec enc = job.enc;
                if (enc == null) return;
                try {
                    while (true) {
                        int idx;
                        byte[] chunk;
                        long pts;
                        synchronized (lock) {
                            if (inIdxQ.isEmpty() || pcmQ.isEmpty()) break;
                            idx = inIdxQ.peek();
                            chunk = pcmQ.peek();
                            pts = pcmPtsQ.peek();
                        }
                        ByteBuffer eb = enc.getInputBuffer(idx);
                        int take = Math.min(eb.capacity(), chunk.length);
                        eb.clear();
                        eb.put(chunk, 0, take);
                        enc.queueInputBuffer(idx, 0, take, pts, 0);
                        synchronized (lock) {
                            inIdxQ.poll();
                            pcmQ.poll();
                            pcmPtsQ.poll();
                            if (take < chunk.length) {
                                pcmQ.addFirst(Arrays.copyOfRange(chunk, take, chunk.length));
                                pcmPtsQ.addFirst(pts + (long) (take / (2.0 * job.pack.channels) * 1e6 / job.pack.sampleRate));
                            }
                        }
                    }
                    synchronized (lock) {
                        if (pcmQ.isEmpty() && decDone[0] && !encEosSent[0] && !inIdxQ.isEmpty()) {
                            int idx = inIdxQ.poll();
                            enc.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            encEosSent[0] = true;
                        }
                    }
                } catch (Throwable t) { job.fail(t); }
            }
        };

        dec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec codec, int index) {
                try {
                    if (decEosQueued[0]) return;
                    ByteBuffer ib = codec.getInputBuffer(index);
                    int n = aex.readSampleData(ib, 0);
                    if (n < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                        decEosQueued[0] = true;
                    } else {
                        long pts = aex.getSampleTime();
                        codec.queueInputBuffer(index, 0, n, pts, 0);
                        aex.advance();
                    }
                } catch (Throwable t) { job.fail(t); }
            }
            @Override public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                try {
                    boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    if (info.size > 0) {
                        ByteBuffer ob = codec.getOutputBuffer(index);
                        byte[] chunk = new byte[info.size];
                        ob.position(info.offset);
                        ob.limit(info.offset + info.size);
                        ob.get(chunk);
                        synchronized (lock) {
                            pcmQ.add(chunk);
                            pcmPtsQ.add(info.presentationTimeUs);
                        }
                        hEnc.post(feed);
                    }
                    codec.releaseOutputBuffer(index, false);
                    if (eos) {
                        synchronized (lock) { decDone[0] = true; }
                        hEnc.post(feed);
                    }
                } catch (Throwable t) { job.fail(t); }
            }
            @Override public void onError(MediaCodec codec, MediaCodec.CodecException e) { job.fail(e); }
            @Override public void onOutputFormatChanged(MediaCodec codec, MediaFormat format) {
                final int sr = format.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                final int ch = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                job.pack.sampleRate = sr;
                job.pack.channels = ch;
                hEnc.post(new Runnable() {
                    public void run() {
                        try {
                            MediaFormat ef = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
                            ef.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
                            ef.setInteger(MediaFormat.KEY_BIT_RATE, 128000);
                            MediaCodec enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                            enc.setCallback(new MediaCodec.Callback() {
                                @Override public void onInputBufferAvailable(MediaCodec c2, int idx) {
                                    synchronized (lock) { inIdxQ.add(idx); }
                                    hEnc.post(feed);
                                }
                                @Override public void onOutputBufferAvailable(MediaCodec c2, int idx, MediaCodec.BufferInfo info) {
                                    try {
                                        boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                                        if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                                            ByteBuffer ob = c2.getOutputBuffer(idx);
                                            byte[] b = new byte[info.size];
                                            ob.position(info.offset);
                                            ob.limit(info.offset + info.size);
                                            ob.get(b);
                                            synchronized (lock) {
                                                job.pack.data.add(b);
                                                job.pack.meta.add(new long[]{info.presentationTimeUs, 0});
                                            }
                                        }
                                        c2.releaseOutputBuffer(idx, false);
                                        if (eos) job.done.countDown();
                                    } catch (Throwable t) { job.fail(t); }
                                }
                                @Override public void onError(MediaCodec c2, MediaCodec.CodecException e) { job.fail(e); }
                                @Override public void onOutputFormatChanged(MediaCodec c2, MediaFormat fmt) {
                                    job.pack.outFmt = fmt;
                                    job.fmtLatch.countDown();
                                }
                            }, hEnc);
                            enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                            enc.start();
                            job.enc = enc;
                            feed.run();
                        } catch (Throwable t) { job.fail(t); }
                    }
                });
            }
        }, hDec);
        dec.configure(aFmt, null, null, 0);
        dec.start();
        return job;
    }

    static void writePack(AudioPack ap, Mux mux) {
        if (mux.aTrack < 0) return;
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        for (int i = 0; i < ap.data.size(); i++) {
            byte[] b = ap.data.get(i);
            long[] md = ap.meta.get(i);
            bi.offset = 0;
            bi.size = b.length;
            bi.presentationTimeUs = md[0];
            bi.flags = 0;
            mux.writeAudio(ByteBuffer.wrap(b), bi);
        }
    }


    static MediaFormat videoEncoderFormat(MediaFormat vFmt, Cfg cfg) {
        int w = vFmt.getInteger(MediaFormat.KEY_WIDTH);
        int h = vFmt.getInteger(MediaFormat.KEY_HEIGHT);
        float fpsF = 30f;
        try {
            if (vFmt.containsKey(MediaFormat.KEY_FRAME_RATE)) fpsF = vFmt.getFloat(MediaFormat.KEY_FRAME_RATE);
        } catch (Throwable t) {
            try { fpsF = vFmt.getInteger(MediaFormat.KEY_FRAME_RATE); } catch (Throwable ignored) { }
        }
        if (fpsF <= 1f || fpsF > 240f) fpsF = 30f;
        int fpsI = Math.max(1, Math.round(fpsF));
        int srcBr = 0;
        try { if (vFmt.containsKey(MediaFormat.KEY_BIT_RATE)) srcBr = vFmt.getInteger(MediaFormat.KEY_BIT_RATE); } catch (Throwable ignored) { }
        double pixRate = (double) w * h * fpsF;
        int cap = (Math.min(w, h) >= 1080) ? 8_000_000 : 4_000_000;
        int br = srcBr > 0 ? (int) (srcBr * cfg.bitrateScale) : (int) (pixRate * 0.08);
        br = Math.min(br, cap);
        br = Math.max(br, (int) (pixRate * 0.03));
        MediaFormat ef = MediaFormat.createVideoFormat("video/avc", w, h);
        ef.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        ef.setInteger(MediaFormat.KEY_BIT_RATE, br);
        ef.setInteger(MediaFormat.KEY_FRAME_RATE, fpsI);
        ef.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.iFrameInterval);
        ef.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        if (cfg.maxBFrames >= 0) ef.setInteger(MediaFormat.KEY_MAX_B_FRAMES, cfg.maxBFrames);
        if (cfg.profile > 0) ef.setInteger(MediaFormat.KEY_PROFILE, cfg.profile);
        if (cfg.level > 0) ef.setInteger(MediaFormat.KEY_LEVEL, cfg.level);
        if (cfg.operatingRate > 0 && cfg.orEnc) {
            ef.setInteger(MediaFormat.KEY_OPERATING_RATE, cfg.operatingRate);
            ef.setInteger(MediaFormat.KEY_PRIORITY, 0);
        }
        return ef;
    }

    /** Transcodes one [startUs, endUs) segment to a video-only mp4; returns {decName, encName}. */


    static void copyAudio(MediaExtractor aex, int aTrack, Mux mux) throws Exception {
        if (mux.aTrack < 0 || aTrack < 0) return;
        try { aex.seekTo(aTrack, 0); } catch (Throwable ignored) { }
        aex.selectTrack(aTrack);
        ByteBuffer buf = ByteBuffer.allocate(512 * 1024);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        int n;
        while ((n = aex.readSampleData(buf, 0)) >= 0) {
            bi.offset = 0;
            bi.size = n;
            bi.presentationTimeUs = aex.getSampleTime();
            bi.flags = 0;
            mux.writeAudio(buf, bi);
            aex.advance();
        }
    }

    static Res remux(Context ctx, Uri uri, File outFile, int rotation, Res r, long t0) throws Exception {
        MediaExtractor rex = new MediaExtractor();
        rex.setDataSource(ctx, uri, null);
        MediaMuxer muxer = new MediaMuxer(outFile.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        if (rotation != 0) muxer.setOrientationHint(rotation);
        int[] map = new int[rex.getTrackCount()];
        Arrays.fill(map, -1);
        boolean any = false;
        for (int i = 0; i < rex.getTrackCount(); i++) {
            MediaFormat f = rex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && (m.startsWith("video/") || m.startsWith("audio/"))) {
                map[i] = muxer.addTrack(f);
                rex.selectTrack(i);
                any = true;
            }
        }
        if (!any) { muxer.release(); throw new IllegalStateException("nothing to remux"); }
        muxer.start();
        ByteBuffer buf = ByteBuffer.allocate(4 * 1024 * 1024);
        MediaCodec.BufferInfo bi = new MediaCodec.BufferInfo();
        long bytes = 0;
        while (true) {
            int ti = rex.getSampleTrackIndex();
            if (ti < 0 || map[ti] < 0) break;
            int n = rex.readSampleData(buf, 0);
            if (n < 0) break;
            bi.offset = 0;
            bi.size = n;
            bi.presentationTimeUs = rex.getSampleTime();
            bi.flags = (rex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            muxer.writeSampleData(map[ti], buf, bi);
            bytes += n;
            rex.advance();
        }
        muxer.stop();
        muxer.release();
        r.mode = "remux";
        r.outBytes = outFile.length();
        r.totalMs = SystemClock.elapsedRealtime() - t0;
        r.note = "passthrough bytes=" + bytes + " " + r.note;
        r.dec = "-"; r.enc = "-";
        r.note += " out=" + verifyOut(outFile);
        return r;
    }
}
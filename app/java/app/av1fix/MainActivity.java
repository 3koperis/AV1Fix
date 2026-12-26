package app.av1fix;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.DialogInterface;
import android.content.pm.PackageManager;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.content.Intent;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    static final String TAG = "AV1Fix";
    static final int REQ_PICK = 41;
    static final int REQ_PERM = 43;

    TextView cardLabel, nameView, metaView, statusView;
    ImageView thumbView;
    Button btnConvert, btnAnother;
    ProgressBar progress;
    LinearLayout card;
    Runnable convertAction, anotherAction;
    Uri pickedUri;
    String pickedName = "video";
    Uri lastOutUri;
    volatile boolean busy;
    final Handler ui = new Handler(Looper.getMainLooper());
    final ExecutorService ex = Executors.newSingleThreadExecutor();

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setContentView(buildUi());
        Intent it = getIntent();
        log("AV1Fix " + appVersion() + " on " + Build.MODEL + " (Android " + Build.VERSION.RELEASE + ")");
        boolean handled = handleIntent(it);
        if (!handled) launchFlow();
    }

    boolean offeredPick = false;

    void launchFlow() {
        maybeAutoPick();
    }

    @Override protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        handleIntent(it);
    }

    boolean handleIntent(Intent it) {
        if (it == null) return false;
        if (Intent.ACTION_SEND.equals(it.getAction()) && it.hasExtra(Intent.EXTRA_STREAM)) {
            Uri u = it.getParcelableExtra(Intent.EXTRA_STREAM);
            if (u != null) {
                pickedUri = u;
                pickedName = displayName(u);
                startConvert(u, pickedName);
            }
            return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ auto-pick newest video

    static class Cand {
        Uri uri; String name; long durMs; int w, h; String vcodec; long key;
    }

    boolean hasMediaPermission() {
        String perm = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE;
        return checkSelfPermission(perm) == PackageManager.PERMISSION_GRANTED;
    }

    void maybeAutoPick() {
        if (busy || offeredPick) return;
        if (!hasMediaPermission()) {
            String perm = Build.VERSION.SDK_INT >= 33 ? Manifest.permission.READ_MEDIA_VIDEO : Manifest.permission.READ_EXTERNAL_STORAGE;
            requestPermissions(new String[]{perm}, REQ_PERM);
            return;
        }
        offeredPick = true;
        ex.submit(new Runnable() { public void run() { findNewestAndAsk(); } });
    }

    @Override public void onRequestPermissionsResult(int req, String[] perms, int[] res) {
        super.onRequestPermissionsResult(req, perms, res);
        if (req == REQ_PERM && res.length > 0 && res[0] == PackageManager.PERMISSION_GRANTED) {
            maybeAutoPick();
        } else if (req == REQ_PERM) {
            log("No media permission — auto-pick disabled, use Convert a video…");
        }
    }

    String shortCodec(String mime) {
        if (mime == null) return "?";
        if (mime.endsWith("av01")) return "AV1";
        if (mime.endsWith("hevc")) return "HEVC";
        if (mime.endsWith("avc") || mime.endsWith("h264")) return "H.264";
        if (mime.endsWith("vp9")) return "VP9";
        if (mime.endsWith("vp8")) return "VP8";
        return mime.replace("video/", "").toUpperCase(Locale.US);
    }

    String fmtDuration(long ms) {
        long s = Math.round(ms / 1000.0);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    Cand queryNewestVideo() {
        Uri col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        String[] proj = {
                MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED,
                MediaStore.Video.Media.DURATION, MediaStore.Video.Media.WIDTH, MediaStore.Video.Media.HEIGHT,
                MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.RELATIVE_PATH
        };
        SharedPreferences prefs = getSharedPreferences("av1fix", MODE_PRIVATE);
        long seen = prefs.getLong("seen_key", -1);
        try (Cursor cur = getContentResolver().query(col, proj, null, null,
                MediaStore.Video.Media.DATE_ADDED + " DESC")) {
            if (cur == null) return null;
            int checked = 0;
            while (cur.moveToNext() && checked < 40) {
                checked++;
                long id = cur.getLong(0);
                String name = cur.getString(1);
                long dm = cur.getLong(2);
                long dur = cur.getLong(3);
                int w = cur.getInt(4), h = cur.getInt(5);
                String mime = cur.getString(6);
                String rel = cur.getString(7);
                if (name == null || dur < 1000) continue;
                if (rel != null && rel.toLowerCase(Locale.US).contains("av1fix")) continue;
                if (name.toLowerCase(Locale.US).endsWith("_h264.mp4")) continue;
                long key = id * 1000003L + dm;
                if (key == seen) return null;   // reached the already-handled newest -> don't offer older ones
                Uri u = ContentUris.withAppendedId(col, id);
                String vcodec = null;
                MediaExtractor mx = null;
                try {
                    mx = new MediaExtractor();
                    mx.setDataSource(this, u, null);
                    for (int i = 0; i < mx.getTrackCount(); i++) {
                        MediaFormat f = mx.getTrackFormat(i);
                        String m = f.getString(MediaFormat.KEY_MIME);
                        if (m != null && m.startsWith("video/")) {
                            vcodec = m;
                            int fw = f.containsKey(MediaFormat.KEY_WIDTH) ? f.getInteger(MediaFormat.KEY_WIDTH) : w;
                            int fh = f.containsKey(MediaFormat.KEY_HEIGHT) ? f.getInteger(MediaFormat.KEY_HEIGHT) : h;
                            w = fw; h = fh;
                            break;
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "autopick sniff failed for " + name + ": " + t);
                    continue;
                } finally {
                    if (mx != null) { try { mx.release(); } catch (Throwable ignored) { } }
                }
                if (vcodec == null) continue;
                if ("video/avc".equals(vcodec)) continue;   // already H.264 -> nothing to convert
                Cand c = new Cand();
                c.uri = u; c.name = name; c.durMs = dur; c.w = w; c.h = h; c.vcodec = vcodec; c.key = key;
                return c;
            }
        } catch (Throwable t) {
            Log.w(TAG, "autopick query failed", t);
        }
        return null;
    }

    void findNewestAndAsk() {
        try {
            final Cand c = queryNewestVideo();
            if (c == null) {
                log("autopick: no new non-H.264 video found");
                Log.i(TAG, "AUTOPICK none");
                ui.post(new Runnable() { public void run() { if (!busy) showEmpty(); } });
                return;
            }
            Log.i(TAG, "AUTOPICK " + c.name + " dur=" + c.durMs + " " + c.w + "x" + c.h + " codec=" + c.vcodec);
            Bitmap bmp = null;
            try {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                mmr.setDataSource(MainActivity.this, c.uri);
                Bitmap full = mmr.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                mmr.release();
                if (full != null) {
                    int tw = 300;
                    int th = Math.max(1, Math.round(full.getHeight() * (tw / (float) full.getWidth())));
                    bmp = Bitmap.createScaledBitmap(full, tw, th, true);
                }
            } catch (Throwable th2) { Log.w(TAG, "thumb failed: " + th2); }
            final Bitmap thumb = bmp;
            ui.post(new Runnable() {
                public void run() {
                    if (isFinishing() || busy) return;
                    showCandidate(c, thumb);
                }
            });
        } catch (Throwable t) {
            Log.w(TAG, "autopick failed", t);
        }
    }

    void markSeen(long key) {
        getSharedPreferences("av1fix", MODE_PRIVATE).edit().putLong("seen_key", key).apply();
    }

    // ------------------------------------------------------------------ UI

    int dp(int v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    GradientDrawable round(int color, int radiusDp, int strokeColor, int strokeDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(color);
        g.setCornerRadius(dp(radiusDp));
        if (strokeColor != 0) g.setStroke(dp(strokeDp), strokeColor);
        return g;
    }

    Button mkFilled(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(0xFF06140B);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setBackground(round(0xFF3DDC84, 16, 0, 0));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52));
        lp.topMargin = dp(16);
        b.setLayoutParams(lp);
        return b;
    }

    Button mkGhost(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextColor(0xFFCBD3DC);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        b.setBackground(round(0x00000000, 14, 0xFF2A323B, 1));
        b.setStateListAnimator(null);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(46));
        lp.topMargin = dp(8);
        b.setLayoutParams(lp);
        return b;
    }

    View buildUi() {
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(0xFF0B0D10);
        sv.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(20), dp(30), dp(20), dp(20));
        sv.addView(root);

        LinearLayout brandRow = new LinearLayout(this);
        brandRow.setOrientation(LinearLayout.HORIZONTAL);
        brandRow.setGravity(Gravity.CENTER_VERTICAL);
        View dot = new View(this);
        dot.setBackground(round(0xFF3DDC84, 5, 0, 0));
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(10), dp(10));
        dlp.rightMargin = dp(10);
        brandRow.addView(dot, dlp);
        TextView brand = new TextView(this);
        brand.setText("AV1Fix");
        brand.setTextColor(0xFFF4F6F8);
        brand.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        brand.setTypeface(Typeface.DEFAULT_BOLD);
        brand.setLetterSpacing(0.02f);
        brandRow.addView(brand);
        root.addView(brandRow);

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setBackground(round(0xFF14181D, 24, 0, 0));
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(26);
        root.addView(card, clp);

        cardLabel = new TextView(this);
        cardLabel.setText("NEWEST VIDEO");
        cardLabel.setTextColor(0xFF3DDC84);
        cardLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        cardLabel.setTypeface(Typeface.DEFAULT_BOLD);
        cardLabel.setLetterSpacing(0.12f);
        card.addView(cardLabel);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.topMargin = dp(14);
        card.addView(row, rlp);

        thumbView = new ImageView(this);
        thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        thumbView.setBackground(round(0xFF1E242B, 14, 0, 0));
        thumbView.setClipToOutline(true);
        thumbView.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(14));
            }
        });
        LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(dp(72), dp(128));
        tlp.rightMargin = dp(14);
        row.addView(thumbView, tlp);

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        nameView = new TextView(this);
        nameView.setTextColor(0xFFF4F6F8);
        nameView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        nameView.setTypeface(Typeface.DEFAULT_BOLD);
        nameView.setMaxLines(2);
        nameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        col.addView(nameView);

        metaView = new TextView(this);
        metaView.setTextColor(0xFF8A93A0);
        metaView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = dp(6);
        col.addView(metaView, mlp);

        btnConvert = mkFilled("Convert");
        card.addView(btnConvert);
        btnAnother = mkGhost("Choose another video");
        card.addView(btnAnother);

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setIndeterminate(true);
        progress.setProgressTintList(ColorStateList.valueOf(0xFF3DDC84));
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(4));
        plp.topMargin = dp(16);
        progress.setVisibility(View.GONE);
        card.addView(progress, plp);

        statusView = new TextView(this);
        statusView.setTextColor(0xFF6E7781);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        statusView.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        slp.topMargin = dp(22);
        root.addView(statusView, slp);

        btnConvert.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (convertAction != null && !busy) convertAction.run(); }
        });
        btnAnother.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { if (anotherAction != null && !busy) anotherAction.run(); }
        });
        return sv;
    }

    void showCandidate(final Cand c, Bitmap thumb) {
        cardLabel.setText("NEWEST VIDEO");
        nameView.setText(c.name);
        metaView.setText(fmtDuration(c.durMs) + "  ·  " + c.w + "×" + c.h + "  ·  " + shortCodec(c.vcodec));
        if (thumb != null) thumbView.setImageBitmap(thumb); else thumbView.setImageDrawable(null);
        btnConvert.setVisibility(View.VISIBLE);
        btnConvert.setEnabled(true);
        btnConvert.setAlpha(1f);
        btnConvert.setText("Convert");
        btnAnother.setEnabled(true);
        btnAnother.setAlpha(1f);
        btnAnother.setText("Choose another video");
        progress.setVisibility(View.GONE);
        statusView.setText("");
        convertAction = new Runnable() { public void run() {
            markSeen(c.key);
            pickedUri = c.uri;
            pickedName = c.name;
            startConvert(c.uri, c.name);
        } };
        anotherAction = new Runnable() { public void run() { markSeen(c.key); pickVideo(); } };
    }

    void showEmpty() {
        cardLabel.setText("READY");
        nameView.setText("Choose a video to convert");
        metaView.setText("New AV1 downloads show up here automatically");
        thumbView.setImageDrawable(null);
        btnConvert.setVisibility(View.GONE);
        btnAnother.setText("Choose a video");
        btnAnother.setEnabled(true);
        progress.setVisibility(View.GONE);
        statusView.setText("");
        anotherAction = new Runnable() { public void run() { pickVideo(); } };
    }

    void showConverting(String name) {
        cardLabel.setText("CONVERTING");
        nameView.setText(name);
        metaView.setText("On-device · hardware decode + encode");
        btnConvert.setEnabled(false);
        btnAnother.setEnabled(false);
        progress.setVisibility(View.VISIBLE);
        statusView.setText("");
    }

    void showDone(Engine.Res r) {
        cardLabel.setText("DONE");
        nameView.setText("Saved to Movies/AV1Fix");
        metaView.setText(String.format(Locale.US, "%.2f s  ·  %.1f× realtime  ·  %.1f MB",
                r.totalMs / 1000.0, r.speed(), r.outBytes / 1048576.0));
        btnConvert.setVisibility(View.GONE);
        btnAnother.setEnabled(true);
        btnAnother.setText("Convert another video");
        progress.setVisibility(View.GONE);
        statusView.setText("");
        anotherAction = new Runnable() { public void run() { pickVideo(); } };
    }

    void showError(String msg) {
        cardLabel.setText("FAILED");
        nameView.setText("Couldn't convert this video");
        metaView.setText(msg == null ? "" : (msg.length() > 120 ? msg.substring(0, 120) : msg));
        btnConvert.setVisibility(View.GONE);
        btnAnother.setEnabled(true);
        btnAnother.setText("Try another video");
        progress.setVisibility(View.GONE);
        anotherAction = new Runnable() { public void run() { pickVideo(); } };
    }

    String appVersion() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Throwable t) { return "?"; }
    }

    void log(final String s) {
        Log.i(TAG, s);
    }


    void setBusy(final boolean b) {
        busy = b;
        ui.post(new Runnable() {
            public void run() {
                btnConvert.setEnabled(!b);
                btnAnother.setEnabled(!b);
                btnConvert.setAlpha(b ? 0.45f : 1f);
                btnAnother.setAlpha(b ? 0.45f : 1f);
            }
        });
    }

    // ------------------------------------------------------------------ convert flow

    void pickVideo() {
        if (busy) return;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("video/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"video/*", "application/octet-stream"});
        try { startActivityForResult(i, REQ_PICK); } catch (Throwable t) { log("picker failed: " + t); }
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK && res == RESULT_OK && data != null && data.getData() != null) {
            Uri u = data.getData();
            try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Throwable ignored) { }
            pickedUri = u;
            pickedName = displayName(u);
            startConvert(u, pickedName);
        }
    }

    String displayName(Uri u) {
        String name = null;
        try (Cursor c = getContentResolver().query(u, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) name = c.getString(idx);
            }
        } catch (Throwable ignored) { }
        if (name == null || name.isEmpty()) {
            String p = u.getLastPathSegment();
            name = p != null ? p : "video";
            if (!name.contains(".")) name = name + ".mp4";
        }
        return name;
    }

    void copyUriToFile(Uri uri, File dst) throws Exception {
        if ("file".equals(uri.getScheme())) {
            File src = new File(uri.getPath());
            if (src.getAbsolutePath().equals(dst.getAbsolutePath())) return;
        }
        try (InputStream is = getContentResolver().openInputStream(uri);
             OutputStream os = new FileOutputStream(dst)) {
            if (is == null) throw new IllegalStateException("cannot open " + uri);
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    void startConvert(final Uri uri, final String name) {
        if (busy) return;
        setBusy(true);
        ui.post(new Runnable() { public void run() { showConverting(name); } });
        ex.submit(new Runnable() {
            public void run() {
                File inFile = new File(getCacheDir(), "input_tmp.mp4");
                try {
                    copyUriToFile(uri, inFile);
                    File out = new File(getCacheDir(), "converted.mp4");
                    if (out.exists()) out.delete();
                    final Engine.Res r = Engine.convert(MainActivity.this, Uri.fromFile(inFile), out, Engine.best());
                    final Uri pub = publish(out, name);
                    out.delete();
                    ui.post(new Runnable() {
                        public void run() {
                            lastOutUri = pub;
                            setBusy(false);
                            showDone(r);
                            log("CONVERTED " + r.shortLine());
                            openShare(pub);
                        }
                    });
                } catch (final Throwable t) {
                    Log.e(TAG, "convert failed", t);
                    ui.post(new Runnable() {
                        public void run() {
                            setBusy(false);
                            showError(String.valueOf(t));
                            log("FAILED " + t);
                        }
                    });
                } finally {
                    //noinspection ResultOfMethodCallIgnored
                    inFile.delete();
                }
            }
        });
    }

    Uri publish(File f, String srcName) throws Exception {
        String base = srcName.replaceAll("(?i)\\.(mp4|mkv|webm|mov|3gp|m4v|av1)$", "");
        String name = base + "_h264.mp4";
        ContentValues v = new ContentValues();
        v.put(MediaStore.Video.Media.DISPLAY_NAME, name);
        v.put(MediaStore.Video.Media.MIME_TYPE, "video/mp4");
        v.put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/AV1Fix");
        v.put(MediaStore.Video.Media.IS_PENDING, 1);
        Uri col = MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        Uri item = getContentResolver().insert(col, v);
        if (item == null) throw new IllegalStateException("MediaStore insert failed");
        try (OutputStream os = getContentResolver().openOutputStream(item);
             InputStream is = new FileInputStream(f)) {
            if (os == null) throw new IllegalStateException("no output stream");
            byte[] buf = new byte[1 << 20];
            int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        ContentValues done = new ContentValues();
        done.put(MediaStore.Video.Media.IS_PENDING, 0);
        getContentResolver().update(item, done, null, null);
        return item;
    }

    void openShare(Uri u) {
        Intent s = new Intent(Intent.ACTION_SEND);
        s.setType("video/mp4");
        s.putExtra(Intent.EXTRA_STREAM, u);
        s.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivity(Intent.createChooser(s, "Send H.264 video")); } catch (Throwable t) { log("share failed: " + t); }
    }

    // ------------------------------------------------------------------ benchmark









}

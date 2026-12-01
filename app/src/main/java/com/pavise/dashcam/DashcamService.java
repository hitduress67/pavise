package com.pavise.dashcam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.provider.DocumentsContract;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Keeps the recording engine alive while the app is backgrounded.
 *
 * All camera/encoder work happens in Rust. This class owns the Android foreground
 * service, the wake lock, and — when the user picked a Storage Access Framework
 * folder — moving finished segments out of staging into that folder.
 */
public class DashcamService extends Service {

    public static final String ACTION_START = "com.pavise.dashcam.START";
    public static final String ACTION_STOP = "com.pavise.dashcam.STOP";
    /** Test hook: stop the engine but leave the user's intent alone, so recovery can be checked. */
    public static final String ACTION_KILL_ENGINE = "com.pavise.dashcam.KILL_ENGINE";

    private static final String TAG = "Pavise";
    private static final String CHAN = "pavise_recording";
    private static final int NOTIF_ID = 0x9A11;

    public static volatile boolean isRunning = false;
    public static volatile long startedAt = 0L;
    /** Set by the thermal watcher so the UI can explain why recording stopped. */
    public static volatile String thermalNote = "";
    /** Set when sound was requested but the microphone could not be used. */
    public static volatile String audioNote = "";
    /** Set while parking mode holds the frame rate at 5 fps, so the UI can say so. */
    public static volatile String parkingNote = "";

    public static volatile String recoveredNote = "";
    /** True when this session declared the microphone foreground-service type. */
    private boolean useMic;

    private android.os.PowerManager.WakeLock wakeLock;
    private volatile boolean migrating;
    private Thread migrator;
    private Thread thermals;
    private volatile boolean watchingThermals;
    /**
     * The user still wants to be recording, so a stopped engine should be restarted. Public so
     * the Activity can keep its preview engine off the camera while recovery is in progress —
     * otherwise the preview wins the camera and every restart dies with "device disconnected".
     */
    public static volatile boolean wantRecording;
    /** Service is alive, engine is not, and a retry is pending. */
    public static volatile boolean waiting = false;
    private Thread supervisor;
    private String recMode = "back";
    private String recLens = "normal";
    private boolean recAudio = true;
    private int recMaxAge = 0;
    private int retention = 15;
    private int segment = 60;
    private ImpactMonitor impact;
    private Thread parking;
    private volatile boolean watchingParking;
    /** True while the engine is running at the parking frame rate. */
    private volatile boolean parkingActive;

    // ------------------------------------------------------------ lifecycle

    @Override
    public IBinder onBind(Intent i) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            return handleStart(intent);
        } catch (Throwable t) {
            // Anything thrown out of here kills the service, and the user sees a button that
            // does nothing. Record it where Diagnostics can show it.
            Log.e(TAG, "service start failed", t);
            StartFailure.record(this, "service onStartCommand", t);
            try {
                stopRecording();
            } catch (Throwable ignored) {
            }
            return START_NOT_STICKY;
        }
    }

    private int handleStart(Intent intent) {
        String action = intent != null && intent.getAction() != null
                ? intent.getAction() : ACTION_START;

        if (ACTION_STOP.equals(action)) {
            // startForegroundService() obliges us to post a notification within ~5s
            // even when we are about to stop; skipping it throws RemoteServiceException.
            startInForeground("Stopping", false);
            wantRecording = false;
            waiting = false;
            stopRecording();
            return START_NOT_STICKY;
        }

        if (ACTION_KILL_ENGINE.equals(action)) {
            // A foreground service must post its notification promptly, even when it is not
            // starting anything.
            try {
                startInForeground("Loop buffer active", useMic);
            } catch (Throwable ignored) {
            }
            try {
                NativeBridge.nativeStop();
            } catch (Throwable t) {
                Log.w(TAG, "test hook: nativeStop failed", t);
            }
            Log.i(TAG, "test hook: engine stopped with recording still wanted");
            return START_STICKY;
        }

        retention = intent != null ? intent.getIntExtra("retention", 15) : 15;
        String mode = intent != null ? intent.getStringExtra("mode") : "back";
        String lens = intent != null ? intent.getStringExtra("lens") : "normal";
        boolean audio = intent == null || intent.getBooleanExtra("audio", true);
        segment = intent != null ? Math.max(5, intent.getIntExtra("segment", 60)) : 60;
        int maxAge = intent != null ? intent.getIntExtra("max_age_days", 0) : 0;
        if (mode == null) mode = "back";
        if (lens == null) lens = "normal";

        // Android 14 silences the microphone for a foreground service that did not declare
        // the microphone type — a recording that looks perfect and is silent. Declaring it
        // requires the permission at startForeground() time, so drop sound instead of
        // crashing the service if it is missing.
        boolean micOk = audio && checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
        if (audio && !micOk) {
            audioNote = "Sound off — microphone permission was not granted";
            Log.w(TAG, "RECORD_AUDIO missing: recording video only");
        } else {
            audioNote = "";
        }
        if (micOk && "both".equals(mode)) {
            // One microphone, two files: the rear file carries the sound.
            audioNote = "Sound is recorded in the back camera's file (one microphone)";
        }
        useMic = micOk;

        startInForeground("Loop buffer active", micOk);
        acquireWakeLock();

        File dir = Storage.writeDir(this);
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "cannot create " + dir);
            stopRecording();
            return START_NOT_STICKY;
        }

        startedAt = System.currentTimeMillis();
        recMode = mode;
        recLens = lens;
        recAudio = audio;
        recMaxAge = maxAge;
        wantRecording = true;
        waiting = false;
        thermalNote = "";
        // Whoever held the camera for the live preview has to let go first. Two
        // clients on one camera makes the HAL disconnect one of them, and the loser
        // records silence — which is exactly the bug this call exists to prevent.
        // nativeStopPreview() joins its threads, so the device is closed on return.
        try {
            NativeBridge.nativeStopPreview();
        } catch (Throwable ignored) {
        }

        startRecording(retention, mode, lens, audio, segment, maxAge, dir);
        if (Storage.current(this).saf) startMigrator();
        startThermalWatch();

        // Optional crash detection: protect the clip being written so the ring
        // buffer cannot overwrite the one that matters.
        int level = getSharedPreferences(Storage.PREFS, MODE_PRIVATE).getInt("impact", 0);
        impact = ImpactMonitor.start(this, level, () -> {
            try {
                NativeBridge.nativeProtectCurrent();
                Log.i(TAG, "impact detected — current batch locked");
            } catch (Throwable t) {
                Log.w(TAG, "impact lock failed", t);
            }
        }, true);
        // Stillness is tracked whenever recording runs, even with impact lock off,
        // so parking mode works when the user flips the setting mid-recording.
        startParkingWatch();

        // STICKY: if the OS does reclaim us despite the foreground service, restart
        // rather than silently ending the loop.
        return START_STICKY;
    }

    /**
     * Swiping the app off the recents list must not stop recording — that is the
     * whole point of a dashcam. With stopWithTask=false the system keeps us alive,
     * and this hook exists so the behaviour is explicit.
     */
    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
    }

    private void startInForeground(String text, boolean withMic) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null) {
            NotificationChannel ch = new NotificationChannel(
                    CHAN, "Dashcam recording", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }

        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stopPi = PendingIntent.getService(this, 1,
                new Intent(this, DashcamService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHAN)
                : new Notification.Builder(this);

        String where = Storage.current(this).label;
        nb.setContentTitle("Pavise is recording")
                .setContentText(text + " · " + where)
                .setSmallIcon(android.R.drawable.presence_video_online)
                .setColor(0xFFE2622B)
                .setContentIntent(pi)
                .setOngoing(true)
                .addAction(new Notification.Action.Builder(
                        android.R.drawable.ic_media_pause, "Stop", stopPi).build());

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Try the microphone type first (Android 14 silences a service that does not
            // declare it), then camera only, then no type at all. A device that refuses one
            // of these can still record, and which one it refuses is worth knowing.
            int[][] attempts;
            if (withMic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                attempts = new int[][]{
                        {ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
                                | ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE},
                        {ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA},
                };
            } else {
                attempts = new int[][]{{ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA}};
            }
            Throwable lastThrow = null;
            for (int[] type : attempts) {
                try {
                    startForeground(NOTIF_ID, nb.build(), type[0]);
                    useMic = (type[0] & ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE) != 0;
                    if (!useMic && withMic) {
                        audioNote = "Sound off — this device refused the microphone service type";
                    }
                    return;
                } catch (Throwable t) {
                    lastThrow = t;
                    Log.w(TAG, "startForeground type " + type[0] + " refused: " + t);
                    StartFailure.record(this, "startForeground(type " + type[0] + ")", t);
                }
            }
            try {
                // Last resort: let the platform pick from the manifest's declared types.
                startForeground(NOTIF_ID, nb.build());
                useMic = false;
                return;
            } catch (Throwable t) {
                StartFailure.record(this, "startForeground(default)", t);
                throw new IllegalStateException("foreground service refused", lastThrow);
            }
        } else {
            startForeground(NOTIF_ID, nb.build());
        }
    }

    /** Start the engine once, with the parameters the user chose. */
    private synchronized boolean startEngine() {
        // Resolution, frame rate and bitrate come from the power profile: the encoder is
        // the dominant consumer, and 1080p30 costs roughly three times 720p24.
        String profile = getSharedPreferences(Storage.PREFS, MODE_PRIVATE)
                .getString("profile", "balanced");
        int width = 1920, height = 1080, fps = 30, bitrate = 16_000_000;
        if ("efficient".equals(profile)) {
            width = 1280; height = 720; fps = 24; bitrate = 6_000_000;
        } else if ("maximum".equals(profile)) {
            bitrate = 24_000_000;
        }
        if (parkingActive) {
            // Parking mode: same resolution, same encoder, far fewer frames. The
            // bitrate scales down with the frame rate so the files stay small;
            // resolution is deliberately untouched — changing it would send the
            // engine through its size-probe path on every transition.
            fps = ParkingMode.PARKING_FPS;
            bitrate = "efficient".equals(profile) ? 1_500_000 : 2_000_000;
        }
        try {
            // Whoever holds the camera for the live preview has to let go first, or the
            // restart is rejected and the engine dies with "device disconnected".
            try {
                NativeBridge.nativeStopPreview();
            } catch (Throwable ignored) {
            }
            JSONObject cfg = new JSONObject();
            cfg.put("retention_minutes", retention);
            cfg.put("segment_seconds", segment);
            cfg.put("mode", recMode);
            cfg.put("lens", recLens);
            cfg.put("width", width);
            cfg.put("height", height);
            cfg.put("bitrate", bitrate);
            cfg.put("fps", fps);
            cfg.put("audio", recAudio);
            cfg.put("timestamp_overlay", getSharedPreferences(Storage.PREFS, MODE_PRIVATE)
                    .getBoolean("timestamp_overlay", false));
            cfg.put("max_age_days", recMaxAge);
            File dir = Storage.writeDir(this);
            boolean ok = NativeBridge.nativeStart(cfg.toString(), dir.getAbsolutePath());
            isRunning = ok;
            // Surface any .part files the engine stashed on this start, so
            // the main screen can say so instead of silently keeping them.
            // (MainActivity wiring is a follow-up: read recoveredNote in
            // render(), next to thermalNote/audioNote.)
            try {
                org.json.JSONObject st = new org.json.JSONObject(NativeBridge.nativeStatus());
                int n = st.optInt("recovered_parts", 0);
                recoveredNote = n > 0
                        ? n + (n == 1
                                ? " interrupted clip kept in Recovered/"
                                : " interrupted clips kept in Recovered/")
                        : "";
            } catch (Throwable ignored) {
            }
            if (!ok) {
                Log.e(TAG, "nativeStart refused: " + NativeBridge.nativeStatus());
            }
            return ok;
        } catch (Throwable t) {
            Log.e(TAG, "engine start failed", t);
            isRunning = false;
            return false;
        }
    }

    private void startRecording(int retention, String mode, String lens,
                                boolean audio, int segment, int maxAge, File dir) {
        this.retention = retention;
        this.segment = segment;
        this.recMode = mode;
        this.recLens = lens;
        this.recAudio = audio;
        this.recMaxAge = maxAge;
        wantRecording = true;
        new Thread(() -> {
            if (!startEngine() && !wantRecording) {
                stopRecording();
                return;
            }
            startSupervisor();
        }, "pavise-start").start();
    }

    /**
     * Keep asking the engine whether it is still recording, and restart it if it is not.
     *
     * A dashcam that stops because another app borrowed the camera — which is what happened on
     * a Galaxy S23 FE after ninety minutes, "camera device disconnected" and then silence for
     * the rest of the drive — is not doing its job. The engine is the source of truth here, not
     * a sticky boolean: `nativeStatus()` reports `running`, and only that closes the loop.
     */
    private void startSupervisor() {
        if (supervisor != null && supervisor.isAlive()) {
            return;
        }
        supervisor = new Thread(() -> {
            long delay = 5000;
            while (wantRecording) {
                sleepQuietly(2000);
                if (!wantRecording) {
                    break;
                }
                // Test hook: `touch <files>/kill-engine` stops the engine while leaving the
                // user's intent alone. adb cannot start a foreground service from the shell on
                // modern Android, so this is how the recovery path gets exercised in CI.
                File sentinel = new File(getFilesDir(), "kill-engine");
                if (sentinel.isFile() && sentinel.delete()) {
                    Log.i(TAG, "test hook: engine stopped with recording still wanted");
                    try {
                        NativeBridge.nativeStop();
                    } catch (Throwable t) {
                        Log.w(TAG, "test hook: nativeStop failed", t);
                    }
                    continue;
                }
                boolean alive = engineRunning();
                isRunning = alive;
                if (alive) {
                    if (waiting) {
                        waiting = false;
                        delay = 5000;
                        Log.i(TAG, "recording resumed");
                        try {
                            PaviseLog.note("recording resumed by the supervisor");
                        } catch (Throwable ignored) {
                        }
                        try {
                            startInForeground(statusText(), useMic);
                        } catch (Throwable ignored) {
                        }
                    }
                    continue;
                }
                waiting = true;
                Log.w(TAG, "engine is not running — retrying in " + delay + " ms");
                try {
                    PaviseLog.note("engine stopped (wantRecording) — retry in " + delay + " ms");
                } catch (Throwable ignored) {
                }
                try {
                    startInForeground("Camera unavailable — retrying", false);
                } catch (Throwable ignored) {
                }
                sleepQuietly(delay);
                if (!wantRecording) {
                    break;
                }
                if (startEngine()) {
                    delay = 5000;
                } else {
                    delay = Math.min(delay * 2, 60000);
                }
            }
            waiting = false;
        }, "pavise-supervisor");
        supervisor.start();
    }

    private boolean engineRunning() {
        try {
            JSONObject st = new JSONObject(NativeBridge.nativeStatus());
            return st.optBoolean("running", false);
        } catch (Throwable t) {
            return isRunning;
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    // ------------------------------------------------------- SAF migration

    /**
     * The Rust engine writes to a plain directory, so when the user chose a SAF
     * folder we stage segments in app storage and move each finished one across.
     */
    private void startMigrator() {
        if (migrator != null) return;
        migrating = true;
        migrator = new Thread(() -> {
            while (migrating) {
                try {
                    JSONArray arr = new JSONArray(NativeBridge.nativeTakeClosed());
                    for (int i = 0; i < arr.length(); i++) {
                        moveToTree(arr.getString(i));
                    }
                    if (arr.length() > 0) pruneTree();
                } catch (Throwable t) {
                    Log.w(TAG, "migrate tick failed", t);
                }
                try {
                    Thread.sleep(1200);
                } catch (InterruptedException e) {
                    break;
                }
            }
        }, "pavise-migrate");
        migrator.start();
    }

    private void moveToTree(String path) {
        Storage.Loc l = Storage.current(this);
        if (!l.saf) return;

        File src = new File(path);
        if (!src.isFile()) return;

        try {
            Uri tree = Uri.parse(l.tree);
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree));
            ContentResolver cr = getContentResolver();

            Uri doc = null;
            try {
                doc = DocumentsContract.createDocument(cr, parent, "video/mp4", src.getName());
            } catch (Throwable first) {
                // A same-named document (e.g. two cameras opened in the same second)
                // makes createDocument throw; retry once with a unique suffix.
                String alt = src.getName().replace(".mp4",
                        "_" + (System.currentTimeMillis() % 100000) + ".mp4");
                doc = DocumentsContract.createDocument(cr, parent, "video/mp4", alt);
            }
            if (doc == null) {
                Log.w(TAG, "createDocument returned null for " + src.getName());
                return;
            }

            try (InputStream in = new FileInputStream(src);
                 OutputStream out = cr.openOutputStream(doc)) {
                if (out == null) throw new IllegalStateException("no output stream");
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            }
            if (src.delete()) {
                Log.i(TAG, "moved " + src.getName() + " to SAF folder");
            }
        } catch (Throwable t) {
            // Keep the staged file: never lose a recording to a failed copy.
            Log.w(TAG, "could not move " + path, t);
        }
    }

    /** Mirror the retention window inside the SAF folder. */
    private void pruneTree() {
        Storage.Loc l = Storage.current(this);
        if (!l.saf) return;
        try {
            Uri tree = Uri.parse(l.tree);
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree));
            ContentResolver cr = getContentResolver();
            List<String[]> rows = new ArrayList<>();
            android.database.Cursor c = cr.query(children, new String[]{
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED}, null, null, null);
            if (c == null) return;
            while (c.moveToNext()) {
                String name = c.getString(1);
                // Locked clips are the ones that matter: never prune them, or the
                // impact lock would be undone the moment the window rolls over.
                if (name != null && name.contains("_lock")) continue;
                if (name != null && name.endsWith(".part")) continue;
                rows.add(new String[]{c.getString(0), c.getString(2)});
            }
            c.close();

            rows.sort((a, b) -> {
                long x = a[1] == null ? 0 : Long.parseLong(a[1]);
                long y = b[1] == null ? 0 : Long.parseLong(b[1]);
                return Long.compare(x, y);
            });

            int keep = (retention * 60) / Math.max(5, segment) + 1;
            while (rows.size() > keep) {
                String[] oldest = rows.remove(0);
                DocumentsContract.deleteDocument(cr,
                        DocumentsContract.buildDocumentUriUsingTree(tree, oldest[0]));
            }
        } catch (Throwable t) {
            Log.w(TAG, "prune failed", t);
        }
    }

    // ------------------------------------------------------- thermal guard

    /**
     * Two 1080p encoders is the heaviest sustained load a phone takes. When the
     * platform reports SEVERE the encoder is about to be throttled, which shows up
     * as a recording that stops by itself with a truncated batch — so stop first and
     * finalise the clip while the file is still writable.
     */
    private void startThermalWatch() {
        if (watchingThermals) return;
        watchingThermals = true;
        thermals = new Thread(() -> {
            while (watchingThermals && isRunning) {
                int st = Thermal.status(this);
                String note = Thermal.advice(st);
                thermalNote = note;
                if (Thermal.tooHot(st)) {
                    Log.w(TAG, "thermal status " + Thermal.label(st) + " — stopping recording");
                    break;
                }
                try {
                    Thread.sleep(15_000);
                } catch (InterruptedException e) {
                    break;
                }
            }
            if (watchingThermals && isRunning && Thermal.tooHot(Thermal.status(this))) {
                // Retrying into an overheated phone would just make it hotter.
                wantRecording = false;
                stopRecording();
            }
        }, "pavise-thermal");
        thermals.start();
    }

    private void stopThermalWatch() {
        watchingThermals = false;
        if (thermals != null) {
            thermals.interrupt();
            thermals = null;
        }
    }

    // ------------------------------------------------------- parking mode

    /**
     * Parking mode, v1: low frame rate while the car is parked — see ParkingMode
     * for the rule itself. The watcher only ever changes the frame rate of a
     * recording that is already running: it never starts the service, never
     * starts the engine from rest, and it stands down the moment the thermal
     * guard or a stop takes the engine down (wantRecording / engineRunning()).
     * No receiver and no manifest change: charging and screen state are read
     * synchronously from the sticky battery intent and PowerManager.
     */
    private void startParkingWatch() {
        if (watchingParking) return;
        watchingParking = true;
        parking = new Thread(() -> {
            while (watchingParking && wantRecording) {
                try {
                    Thread.sleep(ParkingMode.TICK_MS);
                } catch (InterruptedException e) {
                    break;
                }
                if (!watchingParking || !wantRecording) break;
                try {
                    tickParking();
                } catch (Throwable t) {
                    Log.w(TAG, "parking tick failed", t);
                }
            }
        }, "pavise-parking");
        parking.start();
    }

    private void tickParking() {
        boolean enabled = getSharedPreferences(Storage.PREFS, MODE_PRIVATE)
                .getBoolean("parking_mode", false);
        boolean recording = engineRunning();
        boolean charging = Battery.isCharging(this);
        boolean screenOff = Battery.isScreenOff(this);
        // No accelerometer, no stillness reading, no parking: fail closed.
        long stillMs = impact != null ? impact.stillForMs() : 0;
        ParkingMode.Verdict v = ParkingMode.evaluate(
                enabled, recording, charging, screenOff, stillMs, parkingActive);
        if (v.decision == ParkingMode.Decision.ENTER) {
            applyParking(true, v.reason);
        } else if (v.decision == ParkingMode.Decision.EXIT) {
            applyParking(false, v.reason);
        }
    }

    /** Notification text that says which frame rate the engine is running at. */
    private String statusText() {
        return parkingActive ? "Parking mode · 5 fps" : "Loop buffer active";
    }

    /**
     * Switch the running engine between normal and parking frame rates.
     *
     * The engine only takes fps as a start-time config value, so the switch is
     * an engine restart — the same stop/start the supervisor already does on
     * recovery, and the same path the KILL_ENGINE test hook exercises. The
     * restart closes the current segment cleanly (no .part left behind) and
     * opens a new one; the cost is a short gap with no frames at each
     * transition. The exit gap is the one that matters: it is typically a
     * second or two on a warm camera, but the engine's frame probe allows up
     * to 8 s, so "back to full speed within 2 s" is a target to measure on a
     * real phone, not a guarantee of this design. Exit triggers (screen on,
     * unplug) fire before the car moves, which is what makes the gap tolerable.
     * Synchronized with startEngine(): the supervisor must not restart the
     * engine with the old frame rate halfway through a transition, and a
     * supervisor restart during parking must pick the parking frame rate up
     * from parkingActive — which it does, because it goes through startEngine().
     */
    private synchronized void applyParking(boolean on, String reason) {
        if (on == parkingActive) return;
        if (!wantRecording || !engineRunning()) return;
        parkingActive = on;
        parkingNote = on ? "Parking mode · 5 fps" : "";
        String line = on ? "parking mode on: " + reason : "parking mode off: " + reason;
        Log.i(TAG, line);
        try {
            PaviseLog.note(line);
        } catch (Throwable ignored) {
        }
        // `waiting` keeps the main screen on RECORDING across the gap, and the
        // supervisor owns it from here if the restart fails and it has to retry.
        waiting = true;
        try {
            NativeBridge.nativeStop();
        } catch (Throwable t) {
            Log.w(TAG, "parking transition: nativeStop failed", t);
        }
        if (wantRecording) {
            startEngine();
            try {
                startInForeground(statusText(), useMic);
            } catch (Throwable ignored) {
            }
        }
        if (engineRunning()) {
            waiting = false;
        }
    }

    private void stopParkingWatch() {
        watchingParking = false;
        parkingActive = false;
        parkingNote = "";
        if (parking != null) {
            parking.interrupt();
            parking = null;
        }
    }

    // ------------------------------------------------------------- teardown

    private void stopRecording() {
        waiting = false;
        migrating = false;
        stopThermalWatch();
        stopParkingWatch();
        // An in-flight parking transition holds the service monitor while it
        // restarts the engine; wait for it before stopping, or it could
        // restart the engine after this stop.
        synchronized (this) {
        }
        if (impact != null) {
            impact.stop();
            impact = null;
        }
        if (migrator != null) {
            migrator.interrupt();
            migrator = null;
        }
        try {
            NativeBridge.nativeStop();
        } catch (Throwable t) {
            Log.e(TAG, "nativeStop failed", t);
        }
        isRunning = false;
        releaseWakeLock();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE);
        } else {
            stopForeground(true);
        }
        stopSelf();
    }

    private void acquireWakeLock() {
        if (wakeLock != null) return;
        try {
            android.os.PowerManager pm =
                    (android.os.PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            wakeLock = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK, "pavise:recording");
            wakeLock.setReferenceCounted(false);
            wakeLock.acquire();
        } catch (Throwable t) {
            Log.w(TAG, "wake lock unavailable", t);
            wakeLock = null;
        }
    }

    private void releaseWakeLock() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
        wakeLock = null;
    }

    @Override
    public void onDestroy() {
        wantRecording = false;
        waiting = false;
        stopParkingWatch();
        // See stopRecording(): let an in-flight parking transition finish
        // before tearing the engine down.
        synchronized (this) {
        }
        if (isRunning) {
            try {
                NativeBridge.nativeStop();
            } catch (Throwable ignored) {
            }
            isRunning = false;
        }
        migrating = false;
        releaseWakeLock();
        super.onDestroy();
    }
}

package com.pavise.dashcam;

import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.service.quicksettings.Tile;
import android.service.quicksettings.TileService;

/**
 * Quick Settings tile: start/stop recording without opening the app.
 *
 * The tile mirrors the main screen's primary button exactly: it sends the
 * same intents MainActivity.toggle() sends (DashcamService.ACTION_START
 * with the saved preferences as extras, DashcamService.ACTION_STOP), so
 * there is no second recording path to keep in sync. Tile state comes
 * from DashcamService.isRunning / wantRecording, the same source of
 * truth the main screen uses.
 *
 * API 24+ (TileService); minSdk is 26, so no version guard is needed.
 *
 * MUST VERIFY ON A DEVICE before shipping: starting a foreground
 * service from a tile tap on Android 12+ is believed to count as a
 * user interaction (like a notification action), but that is not
 * proven here. If it throws, the fallback below opens MainActivity
 * with autostart=true, which starts recording from the foreground.
 * See qs-tile-NOTES.md.
 */
public class PaviseTileService extends TileService {

    @Override
    public void onStartListening() {
        super.onStartListening();
        refresh();
    }

    @Override
    public void onClick() {
        super.onClick();
        try {
            if (DashcamService.isRunning || DashcamService.wantRecording) {
                Intent svc = new Intent(this, DashcamService.class);
                svc.setAction(DashcamService.ACTION_STOP);
                startForegroundService(svc);
            } else {
                startRecording();
            }
        } catch (Throwable t) {
            // A tile that throws leaves the user with a dead tile and no
            // error anywhere. Record it where Diagnostics can show it,
            // then fall back to starting from the foreground activity.
            StartFailure.record(this, "tile toggle", t);
            try {
                Intent main = new Intent(this, MainActivity.class);
                main.putExtra("autostart", true);
                main.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(main);
            } catch (Throwable ignored) {
            }
        }
        refresh();
    }

    private void startRecording() {
        SharedPreferences prefs = getSharedPreferences(Storage.PREFS, MODE_PRIVATE);
        Intent svc = new Intent(this, DashcamService.class);
        svc.setAction(DashcamService.ACTION_START);
        // Same extras MainActivity.toggle() sends (MainActivity.java:799-806).
        svc.putExtra("retention", prefs.getInt("retention", 15));
        svc.putExtra("mode", prefs.getString("mode", "back"));
        svc.putExtra("lens", prefs.getString("lens", "normal"));
        svc.putExtra("audio", prefs.getBoolean("audio", true));
        svc.putExtra("segment", prefs.getInt("segment", 60));
        svc.putExtra("max_age_days", prefs.getInt("max_age_days", 0));
        startForegroundService(svc);
    }

    private void refresh() {
        Tile tile = getQsTile();
        if (tile == null) return;
        boolean running = DashcamService.isRunning || DashcamService.wantRecording;
        tile.setState(running ? Tile.STATE_ACTIVE : Tile.STATE_INACTIVE);
        tile.setLabel(running ? "Recording" : "Pavise");
        tile.setIcon(Icon.createWithResource(this, R.drawable.ic_tile_record));
        tile.updateTile();
    }
}

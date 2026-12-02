package com.pavise.dashcam;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.MediaController;
import android.widget.TextView;
import android.widget.Toast;
import android.widget.VideoView;

/**
 * Plays one recorded clip inside the app.
 *
 * RecordingProvider hands out a content:// URI, so this needs no file access and no
 * storage permission — the same URI is what Share hands to other apps.
 */
public class PlayerActivity extends Activity {

    public static final String EXTRA_TITLE = "title";

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        Uri uri = getIntent().getData();

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        int m = Ui.dp(this, Ui.MARGIN);
        root.setPadding(m, Ui.dp(this, 18), m, Ui.dp(this, 18));

        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView back = Ui.text(this, "‹ Back", 13f, Ui.DIM);
        back.setPadding(0, Ui.dp(this, 8), Ui.dp(this, 14), Ui.dp(this, 8));
        back.setOnClickListener(v -> finish());
        header.addView(back);

        String title = getIntent().getStringExtra(EXTRA_TITLE);
        TextView name = Ui.text(this, title == null ? "Recording" : title, 15f, Ui.TEXT);
        name.setTypeface(Typeface.DEFAULT_BOLD);
        header.addView(name, new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(header);

        VideoView video = new VideoView(this);
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f);
        vlp.topMargin = Ui.dp(this, 12);
        video.setLayoutParams(vlp);

        MediaController controls = new MediaController(this);
        controls.setAnchorView(video);
        video.setMediaController(controls);

        root.addView(video);
        setContentView(root);
        // API 35+ enforces edge-to-edge: draw behind the bars, pad by the insets.
        // The video keeps the remaining space; the MediaController sits above the
        // navigation bar instead of behind it.
        Ui.edgeToEdge(this, root);

        if (uri == null) {
            Toast.makeText(this, "No clip to play", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }
        try {
            video.setVideoURI(uri);
            video.setOnPreparedListener(mp -> video.start());
            video.setOnErrorListener((mp, what, extra) -> {
                Toast.makeText(this, "This clip cannot be played", Toast.LENGTH_LONG).show();
                return true;
            });
        } catch (Throwable t) {
            Toast.makeText(this, "Playback failed: " + t, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        // A dashcam app must not keep decoding video in the background.
        View v = findViewById(android.R.id.content);
        if (v != null) {
            v.clearFocus();
        }
    }
}

package com.pavise.dashcam;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.SharedPreferences;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.Toast;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Locale;

/**
 * PIN lock for the app.
 *
 * A dashcam runs unattended in a car, so the phone can be picked up by anyone while
 * it is still recording. Alibi ships this as its "app lock"; we keep it to a PIN
 * because BiometricPrompt needs androidx.biometric, which needs Gradle.
 *
 * Only a salted SHA-256 of the PIN is stored — never the PIN — and the comparison is
 * constant-time.
 */
final class AppLock {

    private static final String KEY_HASH = "lock_hash";
    private static final String KEY_SALT = "lock_salt";
    private static final String KEY_UNLOCKED_UNTIL = "lock_unlocked_until";

    /** Stay unlocked this long after a successful unlock: opening twice is normal. */
    private static final long GRACE_MS = 60_000L;

    /** Value captured by the first field of a change-PIN flow. */
    private static String pendingFirst = "";

    private AppLock() {}

    static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(Storage.PREFS, Context.MODE_PRIVATE);
    }

    static boolean isSet(Context c) {
        String h = prefs(c).getString(KEY_HASH, "");
        return h != null && !h.isEmpty();
    }

    static void set(Context c, String pin) {
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        String s = hex(salt);
        prefs(c).edit()
                .putString(KEY_SALT, s)
                .putString(KEY_HASH, hash(pin, s))
                .putLong(KEY_UNLOCKED_UNTIL, System.currentTimeMillis() + GRACE_MS)
                .apply();
    }

    static void clear(Context c) {
        prefs(c).edit().remove(KEY_HASH).remove(KEY_SALT).remove(KEY_UNLOCKED_UNTIL).apply();
    }

    static boolean inGrace(Context c) {
        return System.currentTimeMillis() < prefs(c).getLong(KEY_UNLOCKED_UNTIL, 0L);
    }

    static void markUnlocked(Context c) {
        prefs(c).edit().putLong(KEY_UNLOCKED_UNTIL,
                System.currentTimeMillis() + GRACE_MS).apply();
    }

    static boolean check(Context c, String pin) {
        SharedPreferences p = prefs(c);
        String salt = p.getString(KEY_SALT, "");
        String stored = p.getString(KEY_HASH, "");
        if (salt.isEmpty() || stored.isEmpty()) return true;
        boolean ok = constantTimeEquals(stored, hash(pin, salt));
        if (ok) markUnlocked(c);
        return ok;
    }

    /**
     * Block the activity behind a PIN prompt. Returns true when a dialog was shown, so
     * the caller skips its normal work (camera preview, status polling) until unlocked.
     */
    static boolean gate(final Activity a) {
        if (!isSet(a) || inGrace(a)) return false;
        ask(a, "Pavise is locked", "Enter your PIN", false, new PinSink() {
            @Override
            public void onPin(AlertDialog d, String pin) {
                if (check(a, pin)) {
                    d.dismiss();
                    a.recreate();
                } else {
                    Toast.makeText(a, "Wrong PIN", Toast.LENGTH_SHORT).show();
                    clearField(d);
                }
            }
        }, new Runnable() {
            @Override
            public void run() {
                a.finishAndRemoveTask();
            }
        });
        return true;
    }

    /** Set or change the PIN: ask twice, require 4–8 digits, then persist. */
    static void changeDialog(final Activity a, final Runnable after) {
        pendingFirst = "";
        ask(a, isSet(a) ? "Change PIN" : "Set a PIN", "New PIN (4–8 digits)", true,
                new PinSink() {
                    @Override
                    public void onPin(AlertDialog d, String pin) {
                        pendingFirst = pin;
                        d.dismiss();
                        confirmStep(a, after);
                    }
                }, null);
    }

    private static void confirmStep(final Activity a, final Runnable after) {
        ask(a, "Confirm PIN", "Repeat the PIN", true, new PinSink() {
            @Override
            public void onPin(AlertDialog d, String pin) {
                if (!pendingFirst.equals(pin)) {
                    Toast.makeText(a, "PINs do not match", Toast.LENGTH_SHORT).show();
                    d.dismiss();
                    pendingFirst = "";
                    changeDialog(a, after);
                    return;
                }
                set(a, pin);
                pendingFirst = "";
                d.dismiss();
                Toast.makeText(a, "PIN set — Pavise asks for it when opened",
                        Toast.LENGTH_LONG).show();
                if (after != null) after.run();
            }
        }, null);
    }

    /** Verify the current PIN before letting the user remove it. */
    static void askExistingPin(final Activity a, final Runnable onOk) {
        ask(a, "Enter current PIN", "Current PIN", true, new PinSink() {
            @Override
            public void onPin(AlertDialog d, String pin) {
                if (check(a, pin)) {
                    d.dismiss();
                    onOk.run();
                } else {
                    Toast.makeText(a, "Wrong PIN", Toast.LENGTH_SHORT).show();
                    clearField(d);
                }
            }
        }, null);
    }

    private interface PinSink {
        void onPin(AlertDialog dialog, String pin);
    }

    /**
     * One PIN field. The positive button is overridden so a rejected PIN leaves the
     * dialog open instead of dismissing it.
     */
    private static void ask(final Activity a, String title, String hint, boolean cancelable,
                            final PinSink sink, final Runnable onCancel) {
        final EditText in = new EditText(a);
        in.setInputType(InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        in.setHint(hint);
        in.setTextColor(Ui.TEXT);
        in.setHintTextColor(Ui.DIM);
        in.setSingleLine(true);

        LinearLayout box = new LinearLayout(a);
        box.setOrientation(LinearLayout.VERTICAL);
        int m = Ui.dp(a, 20);
        box.setPadding(m, Ui.dp(a, 6), m, 0);
        box.addView(in);

        final AlertDialog d = new AlertDialog.Builder(a)
                .setTitle(title)
                .setView(box)
                .setCancelable(cancelable)
                .setPositiveButton("OK", null)
                .setNegativeButton("Cancel", null)
                .create();

        d.setOnShowListener(new DialogInterface.OnShowListener() {
            @Override
            public void onShow(DialogInterface dialog) {
                d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
                    String pin = in.getText().toString().trim();
                    if (pin.length() < 4 || pin.length() > 8) {
                        Toast.makeText(a, "4 to 8 digits", Toast.LENGTH_SHORT).show();
                        in.setText("");
                        return;
                    }
                    sink.onPin(d, pin);
                });
                d.getButton(AlertDialog.BUTTON_NEGATIVE).setOnClickListener(v -> {
                    pendingFirst = "";
                    d.dismiss();
                    if (onCancel != null) onCancel.run();
                });
            }
        });
        d.setCanceledOnTouchOutside(cancelable);
        d.show();
    }

    private static void clearField(AlertDialog d) {
        try {
            EditText e = findEdit(d.getWindow().getDecorView());
            if (e != null) e.setText("");
        } catch (Throwable ignored) {
        }
    }

    private static EditText findEdit(android.view.View v) {
        if (v instanceof EditText) return (EditText) v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                EditText e = findEdit(g.getChildAt(i));
                if (e != null) return e;
            }
        }
        return null;
    }

    // --------------------------------------------------------------- crypto

    private static String hash(String pin, String salt) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(salt.getBytes("UTF-8"));
            md.update(pin.getBytes("UTF-8"));
            md.update("pavise-lock".getBytes("UTF-8"));
            return hex(md.digest());
        } catch (Throwable t) {
            return "";
        }
    }

    private static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02x", x));
        return sb.toString();
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a.length() != b.length()) return false;
        int diff = 0;
        for (int i = 0; i < a.length(); i++) diff |= a.charAt(i) ^ b.charAt(i);
        return diff == 0;
    }
}

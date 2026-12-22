package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Dialog;
import android.content.Intent;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Navigable Settings sub-screens (Privacy, Blocked Contacts, Background Delivery)
 * rendered with flat grouped tonal rows, inset dividers, and zero decorative borders.
 */
final class SettingsSubScreens {
    interface Host {
        void onRunAsync(Runnable task);
        void onFeedback(String message);
        void onRefresh();
        void onBiometricDisabled();
    }

    private SettingsSubScreens() {}

    static void openPrivacy(
            Activity activity,
            BiometricUnlock biometric,
            boolean shareTyping,
            boolean shareReceipts,
            JSONObject profile,
            int blockedCount,
            int reportsCount,
            Host host,
            Runnable openBlocked) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog page = ChatChrome.page(activity, "Privacy", "Control read receipts, typing & safety", null, null, body);

        TextView syncBadge = new TextView(activity);
        SyzweftDesign.applyText(syncBadge, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        syncBadge.setText("Changes apply immediately on this device.");
        syncBadge.setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 12));
        body.addView(syncBadge);

        LinearLayout signalGroup = flatGroup(activity);
        if (!profile.optString("account_name").isEmpty() && !profile.optBoolean("secondary")) {
            final Switch[] discovery = new Switch[1];
            discovery[0] = addSwitchRow(activity, signalGroup, "Find me by username",
                "Let people start chats using my exact @username. Existing chats stay connected.",
                profile.optBoolean("discoverable"), () -> {
                    Switch toggle = discovery[0];
                    if (!toggle.isEnabled()) return;
                    boolean visible = toggle.isChecked();
                    toggle.setEnabled(false);
                    syncBadge.setText("Saving…");
                    host.onRunAsync(() -> {
                        try {
                            JSONObject result = new JSONObject(NativeTransfer.chatAction(new JSONObject()
                                .put("action", "set_discovery").put("discoverable", visible).toString()));
                            activity.runOnUiThread(() -> {
                                if (activity.isDestroyed()) return;
                                toggle.setEnabled(true);
                                syncBadge.setText(result.optBoolean("pending")
                                    ? "Saved here. The directory updates when online." : "Saved");
                                host.onRefresh();
                            });
                        } catch (Exception e) {
                            activity.runOnUiThread(() -> {
                                if (activity.isDestroyed()) return;
                                toggle.setChecked(!visible);
                                toggle.setEnabled(true);
                                syncBadge.setText(e.getMessage());
                            });
                        }
                    });
                });
            addInsetDivider(activity, signalGroup);
        } else if (profile.optBoolean("secondary")) {
            syncBadge.setText("Manage username discovery in Privacy on your main device.");
        }
        final Switch[] refs = new Switch[2];
        final boolean[] current = { shareTyping, shareReceipts };
        Runnable syncNow = () -> {
            boolean t = refs[0] != null && refs[0].isChecked();
            boolean r = refs[1] != null && refs[1].isChecked();
            current[0] = t;
            current[1] = r;
            syncBadge.setTextColor(SyzweftDesign.ACCENT_BRIGHT);
            syncBadge.setText("Saving…");
            new Thread(() -> {
                try {
                    JSONObject privacy = new JSONObject().put("typing", t).put("receipts", r);
                    NativeTransfer.chatAction(new JSONObject().put("action", "set_privacy")
                        .put("privacy", privacy).toString());
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        syncBadge.setTextColor(SyzweftDesign.STATE_SUCCESS);
                        syncBadge.setText("Saved");
                        host.onRefresh();
                    });
                } catch (Exception err) {
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        syncBadge.setTextColor(SyzweftDesign.STATE_ERROR);
                        syncBadge.setText(err.getMessage());
                    });
                }
            }).start();
        };

        refs[0] = addSwitchRow(activity, signalGroup, "Typing indicators",
            "Let contacts see when you are typing.", shareTyping, syncNow);
        addInsetDivider(activity, signalGroup);
        refs[1] = addSwitchRow(activity, signalGroup, "Read receipts",
            "Tell contacts when you read their messages.", shareReceipts, syncNow);
        body.addView(signalGroup);

        addHeading(activity, body, "Safety & Access");
        LinearLayout safetyGroup = flatGroup(activity);
        final Switch[] preview = new Switch[1];
        android.content.SharedPreferences alerts = activity.getSharedPreferences("alerts",0);
        preview[0] = addSwitchRow(activity, safetyGroup, "Notification previews",
            "Show names and messages on the lock screen. App lock hides previews.",
            alerts.getBoolean("preview",true), () -> {
                boolean enabled = preview[0].isChecked();
                alerts.edit().putBoolean("preview", enabled).apply();
                if (!enabled) MessageService.clearPreviews(activity);
            });
        addInsetDivider(activity, safetyGroup);
        final Switch[] lock = new Switch[1];
        lock[0] = addSwitchRow(activity, safetyGroup, "App lock",
            "Require sign-in after closing Syzweft, including to answer calls. Lock now works once.",
            DeviceSession.required(activity), () -> {
                boolean required = lock[0].isChecked();
                lock[0].setEnabled(false);
                new Thread(() -> {
                    boolean done = DeviceSession.setRequired(activity, required);
                    if (required) MessageService.clearPreviews(activity);
                    activity.runOnUiThread(() -> {
                        if (done && !required && biometric.enabled()) {
                            biometric.disable();
                            host.onBiometricDisabled();
                            page.dismiss();
                        }
                        if (!done) {
                            page.dismiss();
                            host.onFeedback("Could not update app lock. Sign in again.");
                        }
                        lock[0].setEnabled(true);
                    });
                }, "Syzweft app lock").start();
            });
        addInsetDivider(activity, safetyGroup);
        addChevronRow(activity, safetyGroup, R.drawable.chat_block, "Blocked contacts",
            blockedCount == 0 ? "No blocked senders" : blockedCount + (blockedCount == 1 ? " blocked contact" : " blocked contacts"),
            false, () -> {
                page.dismiss();
                openBlocked.run();
            });
        addInsetDivider(activity, safetyGroup);
        addChevronRow(activity, safetyGroup, R.drawable.chat_flag, "Abuse reports",
            reportsCount == 0 ? "No local reports submitted" : reportsCount + (reportsCount == 1 ? " local report" : " local reports"),
            false, () -> host.onFeedback("Reports are stored privately in your local log on this device."));
        if (biometric.enabled()) {
            addInsetDivider(activity, safetyGroup);
            addChevronRow(activity, safetyGroup, R.drawable.chat_lock, "Disable biometric unlock",
                "Require your passphrase every time you open Syzweft", true, () -> {
                    biometric.disable();
                    page.dismiss();
                    host.onBiometricDisabled();
                    host.onFeedback("Biometric unlock disabled.");
                });
        }
        body.addView(safetyGroup);
    }

    static void openBlockedContacts(Activity activity, JSONArray blockedContacts, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, "Blocked contacts",
            "Blocked contacts cannot message or call you", null, null, body);

        if (blockedContacts == null || blockedContacts.length() == 0) {
            LinearLayout empty = flatGroup(activity);
            empty.setPadding(dp(activity, 18), dp(activity, 20), dp(activity, 18), dp(activity, 20));
            TextView t = new TextView(activity);
            SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
            t.setText("No blocked contacts");
            empty.addView(t);
            TextView s = new TextView(activity);
            SyzweftDesign.applyText(s, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            s.setText("Open any contact profile or long-press a conversation row to block them.");
            s.setPadding(0, dp(activity, 4), 0, 0);
            empty.addView(s);
            body.addView(empty);
            return;
        }

        LinearLayout group = flatGroup(activity);
        for (int i = 0; i < blockedContacts.length(); i++) {
            JSONObject blocked = blockedContacts.optJSONObject(i);
            if (blocked == null) continue;
            if (i > 0) addInsetDivider(activity, group);
            String id = blocked.optString("id");
            String name = blocked.optString("label", id.length() > 8 ? id.substring(0, 8) : id);

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
            row.addView(SyzweftDesign.avatar(activity, name, id, "", 40, SyzweftDesign.RADIUS_AVATAR, false));

            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
            TextView nameTv = new TextView(activity);
            SyzweftDesign.applyText(nameTv, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
            nameTv.setText(name);
            col.addView(nameTv);
            TextView idTv = new TextView(activity);
            SyzweftDesign.applyText(idTv, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, true);
            idTv.setTypeface(SyzweftDesign.MONO);
            idTv.setText(id.length() > 16 ? id.substring(0, 16) + "…" : id);
            col.addView(idTv);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));

            TextView unblock = new TextView(activity);
            SyzweftDesign.applyText(unblock, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACTION_INK, false);
            unblock.setText("Unblock");
            unblock.setGravity(Gravity.CENTER);
            unblock.setMinHeight(dp(activity, 36));
            unblock.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
            unblock.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_SM, true));
            SpringEngine.attachPress(unblock);
            unblock.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                unblock.setEnabled(false);
                new Thread(() -> {
                    try {
                        NativeTransfer.chatAction(new JSONObject().put("action", "set_blocked")
                            .put("peer", id).put("blocked", false).toString());
                        activity.runOnUiThread(() -> {
                            dialog.dismiss();
                            host.onFeedback("Unblocked " + name + ".");
                            host.onRefresh();
                        });
                    } catch (Exception err) {
                        activity.runOnUiThread(() -> {
                            unblock.setEnabled(true);
                            host.onFeedback(err.getMessage());
                        });
                    }
                }).start();
            });
            row.addView(unblock);
            group.addView(row);
        }
        body.addView(group);
    }

    static void openBackgroundDelivery(Activity activity) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog page = ChatChrome.page(activity, "Background delivery",
            "Keep encrypted messages & calls arriving reliably", null, null, body);

        LinearLayout infoGroup = flatGroup(activity);
        infoGroup.setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14));
        TextView help = new TextView(activity);
        SyzweftDesign.applyText(help, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        boolean alerts = activity.getSystemService(android.app.NotificationManager.class).areNotificationsEnabled();
        help.setText(PushDelivery.enabled(activity)
            ? "Android push is connected. You can swipe away Syzweft and still receive private alerts."
            : "Direct delivery is active. Keep Syzweft open while it connects to Android push. Direct-only chats need a live connection.");
        help.setLineSpacing(dp(activity, 3), 1f);
        infoGroup.addView(help);
        body.addView(infoGroup);

        addHeading(activity, body, "System settings");
        LinearLayout actions = flatGroup(activity);
        addChevronRow(activity, actions, R.drawable.chat_bell, "Messages and calls",
            alerts ? "Check sound and lock screen alerts" : "Notifications are off", false, () -> {
                activity.startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, activity.getPackageName()));
            });
        if (Build.VERSION.SDK_INT >= 34) {
            addInsetDivider(activity, actions);
            addChevronRow(activity, actions, R.drawable.chat_phone, "Full-screen calls",
                IncomingCallActivity.allowed(activity) ? "Allowed on the lock screen" : "Allow calls to wake the screen",
                false, () -> {
                    try {
                        activity.startActivity(new Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                            Uri.parse("package:" + activity.getPackageName())));
                    } catch (android.content.ActivityNotFoundException unavailable) {
                        activity.startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + activity.getPackageName())));
                    }
                });
        }
        body.addView(actions);
    }

    private static Switch addSwitchRow(Activity activity, LinearLayout group, String title, String hint,
            boolean initial, Runnable onToggle) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 12), dp(activity, 14));

        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        t.setText(title);
        copy.addView(t);
        TextView h = new TextView(activity);
        SyzweftDesign.applyText(h, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        h.setText(hint);
        h.setPadding(0, dp(activity, 2), dp(activity, 10), 0);
        copy.addView(h);
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));

        Switch toggle = ChatChrome.styledSwitch(activity, title, initial);
        row.addView(toggle);
        row.setOnClickListener(v -> toggle.performClick());
        toggle.setOnCheckedChangeListener((btn, checked) -> {
            SpringEngine.Haptics.toggle(btn, checked);
            if (onToggle != null) onToggle.run();
        });
        group.addView(row);
        return toggle;
    }

    private static void addChevronRow(Activity activity, LinearLayout group, int iconRes,
            String title, String subtitle, boolean danger, Runnable onClick) {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
        row.setMinimumHeight(dp(activity, 56));
        row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
        SpringEngine.attachPress(row);

        ImageView ico = new ImageView(activity);
        ico.setImageDrawable(SyzweftDesign.icon(activity, iconRes,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.ACCENT_BRIGHT));
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(activity, 20), dp(activity, 20));
        ilp.setMarginEnd(dp(activity, 14));
        row.addView(ico, ilp);

        LinearLayout copy = new LinearLayout(activity);
        copy.setOrientation(LinearLayout.VERTICAL);
        TextView t = new TextView(activity);
        SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.MEDIUM,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
        t.setText(title);
        copy.addView(t);
        if (subtitle != null && !subtitle.isEmpty()) {
            TextView s = new TextView(activity);
            SyzweftDesign.applyText(s, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            s.setText(subtitle);
            s.setPadding(0, dp(activity, 2), 0, 0);
            copy.addView(s);
        }
        row.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));

        if (!danger) {
            ImageView chev = new ImageView(activity);
            chev.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_TERTIARY));
            row.addView(chev, new LinearLayout.LayoutParams(dp(activity, 16), dp(activity, 16)));
        }
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            onClick.run();
        });
        group.addView(row);
    }

    private static LinearLayout flatGroup(Activity activity) {
        LinearLayout g = new LinearLayout(activity);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        return g;
    }

    private static void addHeading(Activity activity, LinearLayout parent, String title) {
        TextView h = new TextView(activity);
        SyzweftDesign.applyText(h, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_TERTIARY, false);
        h.setText(title);
        h.setAccessibilityHeading(true);
        h.setPadding(dp(activity, 4), dp(activity, 18), dp(activity, 4), dp(activity, 8));
        parent.addView(h);
    }

    private static void addInsetDivider(Activity activity, LinearLayout group) {
        View div = new View(activity);
        div.setBackgroundColor(SyzweftDesign.HAIRLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 1);
        lp.setMarginStart(dp(activity, 48));
        group.addView(div, lp);
    }

    private static int dp(Activity activity, int n) {
        return SyzweftDesign.dp(activity, n);
    }
}

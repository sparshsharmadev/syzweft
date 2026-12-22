package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.text.format.Formatter;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.function.Consumer;

/**
 * Modular pairing, QR invitation, device migration, find-in-chat, and 3-column borderless
 * shared media screens built strictly on SyzweftDesign and SpringEngine.
 */
final class PairingMediaScreens {
    interface Host {
        void onOpenConversation(String target);
        void onPickAttachmentFor(String target);
        void onSaveAttachment(String peer, String author, String id, String name);
        void onJumpToQuote(JSONObject hit);
        void onScanInvite();
        void onScanMove();
        void onResetChat();
        void onRefresh();
        void onFeedback(String message);
        void onShowError(Exception error);
        void onMoveReceiveDone(JSONObject network);
        Dialog onBottomSheet(String title, LinearLayout body);
        boolean isOpen();
        String chatStatePath();
        boolean isDirectOnly();
        String getRelayUrl();
    }

    private PairingMediaScreens() {}

    static void openInviteQr(Activity activity, JSONObject data, Host host) {
        String link = data.optString("link");
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = host.onBottomSheet("Invite a contact", body);

        if (data.optJSONObject("qr") != null) {
            LinearLayout frame = new LinearLayout(activity);
            frame.setGravity(Gravity.CENTER);
            frame.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12));
            frame.setBackground(SyzweftDesign.surface(activity, Color.WHITE, SyzweftDesign.RADIUS_MD));
            frame.addView(buildQrView(activity, data.optJSONObject("qr")));
            LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(-2, -2);
            flp.gravity = Gravity.CENTER_HORIZONTAL;
            flp.bottomMargin = dp(activity, 14);
            body.addView(frame, flp);
        }

        TextView hint = new TextView(activity);
        SyzweftDesign.applyText(hint, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        hint.setText("Share with one person you trust. Keep Syzweft open while they connect.");
        hint.setGravity(Gravity.CENTER);
        hint.setPadding(0, 0, 0, dp(activity, 14));
        body.addView(hint);

        Button shareBtn = primaryButton(activity, "Share invite link");
        shareBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            dialog.dismiss();
            Intent share = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link);
            activity.startActivity(Intent.createChooser(share, "Share Syzweft invite"));
        });
        body.addView(shareBtn, new LinearLayout.LayoutParams(-1, -2));

        Button copyBtn = tonalButton(activity, "Copy invite link");
        copyBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.confirm(v);
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Syzweft invite", link));
            dialog.dismiss();
            host.onFeedback("Invite link copied.");
        });
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(-1, -2);
        clp.topMargin = dp(activity, 8);
        body.addView(copyBtn, clp);
    }

    static Dialog openPairSheet(Activity activity, String preset, Host host, Runnable onDismiss) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = host.onBottomSheet(preset == null ? "Add contact" : "Connect with contact", body);

        EditText input = styledField(activity, "@username or invite link",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true);
        EditText name = styledField(activity, "Nickname (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false);

        if (preset == null) {
            LinearLayout scanRow = new LinearLayout(activity);
            scanRow.setOrientation(LinearLayout.HORIZONTAL);
            scanRow.setGravity(Gravity.CENTER_VERTICAL);
            scanRow.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12));
            scanRow.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_MD, false));
            SpringEngine.attachPress(scanRow);
            ImageView qrIcon = new ImageView(activity);
            qrIcon.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_qr, SyzweftDesign.ACCENT_BRIGHT));
            LinearLayout.LayoutParams qilp = new LinearLayout.LayoutParams(dp(activity, 22), dp(activity, 22));
            qilp.setMarginEnd(dp(activity, 12));
            scanRow.addView(qrIcon, qilp);
            LinearLayout copy = new LinearLayout(activity);
            copy.setOrientation(LinearLayout.VERTICAL);
            TextView st = new TextView(activity);
            SyzweftDesign.applyText(st, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
            st.setText("Scan QR code");
            copy.addView(st);
            TextView ss = new TextView(activity);
            SyzweftDesign.applyText(ss, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            ss.setText("Use camera to scan friend’s invite");
            copy.addView(ss);
            scanRow.addView(copy, new LinearLayout.LayoutParams(0, -2, 1));
            ImageView chev = new ImageView(activity);
            chev.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_TERTIARY));
            scanRow.addView(chev, new LinearLayout.LayoutParams(dp(activity, 16), dp(activity, 16)));
            scanRow.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                dialog.dismiss();
                host.onScanInvite();
            });
            body.addView(scanRow, new LinearLayout.LayoutParams(-1, -2));

            LinearLayout inviteHead = new LinearLayout(activity);
            inviteHead.setOrientation(LinearLayout.HORIZONTAL);
            inviteHead.setGravity(Gravity.CENTER_VERTICAL);
            inviteHead.setPadding(0, dp(activity, 14), 0, dp(activity, 6));
            TextView inviteLbl = new TextView(activity);
            SyzweftDesign.applyText(inviteLbl, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
            inviteLbl.setText("Username or invite");
            inviteHead.addView(inviteLbl, new LinearLayout.LayoutParams(0, -2, 1));

            TextView paste = new TextView(activity);
            SyzweftDesign.applyText(paste, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
            paste.setText("Paste");
            paste.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
            paste.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_XS, false));
            SpringEngine.attachPress(paste);
            paste.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
                ClipData clip = cm == null ? null : cm.getPrimaryClip();
                if (clip != null && clip.getItemCount() > 0 && clip.getItemAt(0).getText() != null) {
                    input.setText(clip.getItemAt(0).getText().toString().trim());
                    name.requestFocus();
                }
            });
            inviteHead.addView(paste);
            body.addView(inviteHead);
            body.addView(input, new LinearLayout.LayoutParams(-1, -2));
        } else {
            input.setText(preset);
            TextView warn = new TextView(activity);
            SyzweftDesign.applyText(warn, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            warn.setText("Only connect if you trust who shared this invite.");
            warn.setPadding(0, dp(activity, 2), 0, dp(activity, 10));
            body.addView(warn);
        }

        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(-1, -2);
        nlp.topMargin = dp(activity, 10);
        body.addView(name, nlp);

        TextView status = new TextView(activity);
        SyzweftDesign.applyText(status, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.STATE_ERROR, false);
        status.setPadding(0, dp(activity, 8), 0, dp(activity, 6));
        body.addView(status);

        Button connect = primaryButton(activity, "Connect");
        connect.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            String code = input.getText().toString().trim();
            String labelText = name.getText().toString();
            if (code.isEmpty()) {
                SpringEngine.Haptics.reject(v);
                status.setTextColor(SyzweftDesign.STATE_ERROR);
                status.setText("Enter @username or paste an invite first.");
                return;
            }
            connect.setEnabled(false);
            status.setTextColor(SyzweftDesign.TEXT_SECONDARY);
            status.setText("Connecting…");
            new Thread(() -> {
                try {
                    JSONObject res = new JSONObject(NativeTransfer.chatAction(
                        new JSONObject().put("action", "pair").put("invite", code).put("label", labelText).toString()));
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        SpringEngine.Haptics.confirm(v);
                        dialog.dismiss();
                        host.onOpenConversation(res.optString("peer"));
                        host.onFeedback("Contact connected.");
                        host.onRefresh();
                    });
                } catch (Exception err) {
                    activity.runOnUiThread(() -> {
                        connect.setEnabled(true);
                        SpringEngine.Haptics.reject(v);
                        status.setTextColor(SyzweftDesign.STATE_ERROR);
                        status.setText(err.getMessage());
                    });
                }
            }).start();
        });
        body.addView(connect, new LinearLayout.LayoutParams(-1, -2));

        dialog.setOnDismissListener(d -> {
            if (onDismiss != null) onDismiss.run();
        });
        return dialog;
    }

    static void openMoveOptions(Activity activity, boolean hasIdentity, Host host, ExecutorService fileWorker) {
        if (hasIdentity) {
            LinearLayout body = new LinearLayout(activity);
            body.setOrientation(LinearLayout.VERTICAL);
            Dialog dialog = host.onBottomSheet("Move chats to a new phone", body);
            TextView msg = new TextView(activity);
            SyzweftDesign.applyText(msg, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            msg.setText("On the new phone, open Syzweft and choose Move chats before unlocking. Keep both phones open until the transfer completes.");
            msg.setPadding(0, 0, 0, dp(activity, 16));
            body.addView(msg);
            Button scan = primaryButton(activity, "Scan new phone");
            scan.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                dialog.dismiss();
                host.onScanMove();
            });
            body.addView(scan, new LinearLayout.LayoutParams(-1, -2));
        } else {
            openMovePassword(activity, "Receive chats", "Enter the passphrase you use on your old phone.",
                host, secret -> openMoveReceive(activity, secret, host, fileWorker));
        }
    }

    static void openMovePassword(Activity activity, String title, String help, Host host, Consumer<String> proceed) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = host.onBottomSheet(title, body);

        TextView helpView = new TextView(activity);
        SyzweftDesign.applyText(helpView, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        helpView.setText(help);
        helpView.setPadding(0, 0, 0, dp(activity, 12));
        body.addView(helpView);

        EditText pw = styledField(activity, "Device passphrase",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD, false);
        body.addView(pw, new LinearLayout.LayoutParams(-1, -2));

        TextView err = new TextView(activity);
        SyzweftDesign.applyText(err, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.STATE_ERROR, false);
        err.setPadding(0, dp(activity, 8), 0, dp(activity, 6));
        body.addView(err);

        Button next = primaryButton(activity, "Continue");
        next.setOnClickListener(v -> {
            String secret = pw.getText().toString();
            if (secret.isEmpty()) {
                SpringEngine.Haptics.reject(v);
                err.setText("Enter the device passphrase.");
                return;
            }
            pw.setText("");
            dialog.dismiss();
            proceed.accept(secret);
        });
        body.addView(next, new LinearLayout.LayoutParams(-1, -2));
    }

    static void openMoveReceive(Activity activity, String secret, Host host, ExecutorService fileWorker) {
        String job = UUID.randomUUID().toString();
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        Dialog dialog = host.onBottomSheet("Receive chats", body);

        TextView detail = new TextView(activity);
        SyzweftDesign.applyText(detail, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        detail.setText("Preparing a private connection…");
        detail.setGravity(Gravity.CENTER);
        detail.setPadding(0, dp(activity, 6), 0, dp(activity, 14));
        body.addView(detail);

        Button cancel = tonalButton(activity, "Cancel transfer");
        cancel.setOnClickListener(v -> dialog.dismiss());
        body.addView(cancel, new LinearLayout.LayoutParams(-1, -2));
        dialog.setOnDismissListener(d -> NativeTransfer.chatMoveCancel(job));
        if (dialog.getWindow() != null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        boolean directOnly = host.isDirectOnly();
        String relay = host.getRelayUrl();
        fileWorker.execute(() -> {
            try {
                NativeTransfer.chatMoveReceive(host.chatStatePath(), secret, job, directOnly, relay, json -> activity.runOnUiThread(() -> {
                    if (!dialog.isShowing() || activity.isDestroyed()) {
                        NativeTransfer.chatMoveCancel(job);
                        return;
                    }
                    try {
                        LinearLayout frame = new LinearLayout(activity);
                        frame.setPadding(dp(activity, 12), dp(activity, 12), dp(activity, 12), dp(activity, 12));
                        frame.setBackground(SyzweftDesign.surface(activity, Color.WHITE, SyzweftDesign.RADIUS_MD));
                        frame.addView(buildQrView(activity, new JSONObject(json).getJSONObject("qr")));
                        LinearLayout.LayoutParams fLp = new LinearLayout.LayoutParams(-2, -2);
                        fLp.bottomMargin = dp(activity, 12);
                        body.addView(frame, 0, fLp);
                        detail.setText("Scan this code with your old phone. Keep both phones open until complete.");
                    } catch (Exception err) {
                        NativeTransfer.chatMoveCancel(job);
                        detail.setText("Could not generate move QR code.");
                    }
                }));
                JSONObject network = new JSONObject(NativeTransfer.chatNetwork(host.chatStatePath()));
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    dialog.dismiss();
                    host.onMoveReceiveDone(network);
                    host.onFeedback("Chats received. Unlock with your old phone’s passphrase.");
                });
            } catch (Exception err) {
                activity.runOnUiThread(() -> {
                    if (dialog.isShowing()) {
                        dialog.dismiss();
                        host.onShowError(err);
                    }
                });
            }
        });
    }

    static void openMoveSend(Activity activity, String invite, String secret, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog progress = host.onBottomSheet("Moving chats", body);
        progress.setCancelable(false);
        TextView msg = new TextView(activity);
        SyzweftDesign.applyText(msg, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        msg.setText("Keep both phones open. This phone’s chats will lock once the move begins.");
        body.addView(msg);
        if (progress.getWindow() != null) progress.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        new Thread(() -> {
            try {
                NativeTransfer.chatMoveSend(host.chatStatePath(), secret, invite);
                activity.runOnUiThread(() -> {
                    activity.stopService(new Intent(activity, MessageService.class));
                    progress.dismiss();
                    host.onResetChat();
                    host.onFeedback("Chats moved. Open Syzweft on your new phone.");
                });
            } catch (Exception err) {
                activity.runOnUiThread(() -> {
                    activity.stopService(new Intent(activity, MessageService.class));
                    progress.dismiss();
                    host.onResetChat();
                    host.onShowError(err);
                });
            }
        }).start();
    }

    static void openSharedMediaPicker(Activity activity, List<JSONObject> inbox, MediaCache cache, Set<String> saved, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, "Shared media",
            "Browse photos, videos & documents by chat", null, null, body);

        if (inbox == null || inbox.isEmpty()) {
            LinearLayout empty = flatGroup(activity);
            empty.setPadding(dp(activity, 18), dp(activity, 20), dp(activity, 18), dp(activity, 20));
            TextView tv = new TextView(activity);
            SyzweftDesign.applyText(tv, SyzweftDesign.BODY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
            tv.setText("Connect with someone to share files.");
            tv.setPadding(0, 0, 0, dp(activity, 14));
            empty.addView(tv);
            Button add = primaryButton(activity, "Add contact");
            add.setOnClickListener(v -> {
                dialog.dismiss();
                openPairSheet(activity, null, host, null);
            });
            empty.addView(add, new LinearLayout.LayoutParams(-1, -2));
            body.addView(empty);
            return;
        }

        LinearLayout group = flatGroup(activity);
        int idx = 0;
        for (JSONObject contact : inbox) {
            if (idx++ > 0) addInsetDivider(activity, group);
            String id = contact.optString("id");
            String name = contact.optString("label");
            boolean self = contact.optBoolean("is_self");

            LinearLayout row = new LinearLayout(activity);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
            row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
            SpringEngine.attachPress(row);
            row.addView(SyzweftDesign.avatar(activity, name, id, contact.optString("avatar"),
                44, SyzweftDesign.RADIUS_AVATAR, self));

            LinearLayout col = new LinearLayout(activity);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
            TextView t = new TextView(activity);
            SyzweftDesign.applyText(t, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
            t.setText(name);
            col.addView(t);
            TextView s = new TextView(activity);
            SyzweftDesign.applyText(s, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            s.setText(self ? "Notes to self" : contact.has("members")
                ? contact.optInt("members") + " members" : "Encrypted chat");
            col.addView(s);
            row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));

            ImageView chev = new ImageView(activity);
            chev.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_chevron_right, SyzweftDesign.TEXT_TERTIARY));
            row.addView(chev, new LinearLayout.LayoutParams(dp(activity, 16), dp(activity, 16)));
            row.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                dialog.dismiss();
                openSharedMedia(activity, id, contact, cache, saved, null, host);
            });
            group.addView(row);
        }
        body.addView(group);
    }

    static void openSharedMedia(Activity activity, String id, JSONObject contact, MediaCache cache,
            Set<String> savedAttachments, Integer before, Host host) {
        if (contact == null) return;
        boolean blocked = contact.optBoolean("blocked");
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        final Dialog[] dlgRef = new Dialog[1];
        Dialog dialog = ChatChrome.page(activity, contact.optString("label"),
            "Photos, videos & documents", blocked ? null : "Send file", () -> {
                if (dlgRef[0] != null) dlgRef[0].dismiss();
                host.onOpenConversation(id);
                host.onPickAttachmentFor(id);
            }, body);
        dlgRef[0] = dialog;

        TextView caption = new TextView(activity);
        SyzweftDesign.applyText(caption, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, true);
        caption.setText("Loading shared media…");
        caption.setPadding(dp(activity, 4), 0, dp(activity, 4), dp(activity, 12));
        body.addView(caption);

        new Thread(() -> {
            try {
                boolean isGroup = id.length() == 32;
                JSONObject req = new JSONObject().put("action", isGroup ? "group_conversation" : "conversation")
                    .put(isGroup ? "group" : "peer", id).put("limit", 120);
                if (before != null) req.put("before", before);
                JSONObject page = new JSONObject(NativeTransfer.chatAction(req.toString()));
                activity.runOnUiThread(() -> {
                    if (!dialog.isShowing() || !host.isOpen()) return;
                    renderSharedMediaPage(activity, dialog, body, caption, id, contact, page, cache, savedAttachments, before, host);
                });
            } catch (Exception err) {
                activity.runOnUiThread(() -> caption.setText(err.getMessage()));
            }
        }).start();
    }

    private static void renderSharedMediaPage(Activity activity, Dialog dialog, LinearLayout body, TextView caption,
            String id, JSONObject contact, JSONObject page, MediaCache cache,
            Set<String> savedAttachments, Integer before, Host host) {
        JSONArray items = page.optJSONArray("messages");
        if (items == null) return;
        int[] counts = new int[3];
        for (int i = 0; i < items.length(); i++) {
            JSONObject m = items.optJSONObject(i);
            JSONObject file = m == null ? null : m.optJSONObject("attachment");
            if (file == null || file.optJSONObject("voice") != null || m.optBoolean("deleted")) continue;
            int k = MediaCache.kind(file);
            if (k >= 0 && k < 3) counts[k]++;
        }

        LinearLayout tabsRow = new LinearLayout(activity);
        tabsRow.setOrientation(LinearLayout.HORIZONTAL);
        tabsRow.setPadding(0, 0, 0, dp(activity, 12));
        body.addView(tabsRow);

        LinearLayout gallery = new LinearLayout(activity);
        gallery.setOrientation(LinearLayout.VERTICAL);
        body.addView(gallery);

        final TextView[] choices = new TextView[3];
        final int[] selected = { counts[0] > 0 ? 0 : counts[1] > 0 ? 1 : counts[2] > 0 ? 2 : 0 };
        final Runnable[] redraw = new Runnable[1];
        String[] labels = { "Photos", "Videos", "Docs" };
        for (int i = 0; i < 3; i++) {
            final int tab = i;
            TextView tv = new TextView(activity);
            tv.setText(labels[i] + "\n" + counts[i]);
            tv.setContentDescription(labels[i] + ", " + counts[i]);
            tv.setGravity(Gravity.CENTER);
            tv.setMinHeight(dp(activity, 52));
            tv.setPadding(dp(activity, 2), dp(activity, 6), dp(activity, 2), dp(activity, 6));
            SpringEngine.attachPress(tv);
            tv.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                if (tab == selected[0]) return;
                int direction = Integer.compare(tab, selected[0]);
                selected[0] = tab;
                redraw[0].run();
                ChatChrome.slide(gallery, direction);
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, -2, 1);
            if (i > 0) lp.setMarginStart(dp(activity, 8));
            tabsRow.addView(tv, lp);
            choices[i] = tv;
        }

        MediaCache resolvedCache = cache != null ? cache : new MediaCache(activity);
        redraw[0] = () -> {
            gallery.removeAllViews();
            for (int i = 0; i < 3; i++) {
                boolean activeTab = i == selected[0];
                choices[i].setSelected(activeTab);
                SyzweftDesign.applyText(choices[i], SyzweftDesign.CAPTION,
                    activeTab ? SyzweftDesign.SEMIBOLD : SyzweftDesign.MEDIUM,
                    activeTab ? SyzweftDesign.ACTION_INK : SyzweftDesign.TEXT_SECONDARY, true);
                choices[i].setBackground(SyzweftDesign.pressable(activity,
                    activeTab ? SyzweftDesign.ACCENT : SyzweftDesign.SURFACE_CARD,
                    SyzweftDesign.RADIUS_SM, false));
            }
            LinearLayout strip = null;
            LinearLayout docsGroup = null;
            String month = "";
            int columns = 0;
            java.text.SimpleDateFormat monthFormat = new java.text.SimpleDateFormat("MMMM yyyy", Locale.getDefault());
            int count = 0;
            for (int i = items.length() - 1; i >= 0; i--) {
                JSONObject m = items.optJSONObject(i);
                JSONObject file = m == null ? null : m.optJSONObject("attachment");
                if (file == null || file.optJSONObject("voice") != null || m.optBoolean("deleted")) continue;
                int kind = MediaCache.kind(file);
                if (kind != selected[0]) continue;
                String nextMonth = monthFormat.format(new Date(m.optLong("time") * 1000L));
                if (!nextMonth.equals(month)) {
                    month = nextMonth;
                    columns = 0;
                    docsGroup = null;
                    TextView section = new TextView(activity);
                    section.setText(month);
                    section.setAccessibilityHeading(true);
                    section.setPadding(dp(activity, 2), dp(activity, 14), 0, dp(activity, 10));
                    SyzweftDesign.applyText(section, SyzweftDesign.SECONDARY, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
                    gallery.addView(section);
                }
                if (kind != 2) {
                    if (columns++ % 3 == 0) {
                        strip = new LinearLayout(activity);
                        strip.setOrientation(LinearLayout.HORIZONTAL);
                        // Keep incomplete rows aligned with the three-column grid.
                        strip.setWeightSum(3f);
                        gallery.addView(strip);
                    }
                    count++;
                    FrameLayout tile = resolvedCache.card(id, m, true);
                    LinearLayout.LayoutParams size = new LinearLayout.LayoutParams(0, dp(activity, 108), 1);
                    size.setMargins(dp(activity, 2), dp(activity, 2), dp(activity, 2), dp(activity, 2));
                    tile.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob) -> {
                        int side = r - l;
                        if (side > 0 && side != size.height) {
                            size.height = side;
                            v.setLayoutParams(size);
                        }
                    });
                    strip.addView(tile, size);
                    continue;
                }
                if (docsGroup == null) {
                    docsGroup = flatGroup(activity);
                    gallery.addView(docsGroup);
                }
                if (docsGroup.getChildCount() > 0) addInsetDivider(activity, docsGroup);
                count++;
                String name = file.optString("name");
                boolean outgoing = m.optBoolean("outgoing");
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
                FrameLayout badge = new FrameLayout(activity);
                badge.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
                ImageView ico = new ImageView(activity);
                ico.setImageDrawable(SyzweftDesign.icon(activity, R.drawable.chat_files, SyzweftDesign.ACCENT_BRIGHT));
                badge.addView(ico, new FrameLayout.LayoutParams(dp(activity, 20), dp(activity, 20), Gravity.CENTER));
                row.addView(badge, new LinearLayout.LayoutParams(dp(activity, 40), dp(activity, 40)));

                LinearLayout info = new LinearLayout(activity);
                info.setOrientation(LinearLayout.VERTICAL);
                info.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
                TextView fn = new TextView(activity);
                SyzweftDesign.applyText(fn, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
                fn.setText(name);
                fn.setSingleLine(true);
                fn.setEllipsize(TextUtils.TruncateAt.MIDDLE);
                info.addView(fn);
                TextView desc = new TextView(activity);
                SyzweftDesign.applyText(desc, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, true);
                desc.setText((outgoing ? "Sent · " : "Received · ")
                    + Formatter.formatFileSize(activity, file.optLong("length")));
                info.addView(desc);
                row.addView(info, new LinearLayout.LayoutParams(0, -2, 1));

                if (!outgoing || id.length() != 32) {
                    String author = outgoing ? "sent" : m.optString("author");
                    String msgId = m.optString("id");
                    String key = id + ":" + author + ":" + msgId;
                    boolean saved = savedAttachments != null && savedAttachments.contains(key);
                    TextView saveBtn = new TextView(activity);
                    saveBtn.setText(saved ? "Saved" : "Save");
                    saveBtn.setGravity(Gravity.CENTER);
                    saveBtn.setMinHeight(dp(activity, 48));
                    saveBtn.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
                    SyzweftDesign.applyText(saveBtn, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
                        saved ? SyzweftDesign.ACCENT_BRIGHT : SyzweftDesign.ACTION_INK, false);
                    saveBtn.setBackground(SyzweftDesign.pressable(activity,
                        saved ? SyzweftDesign.ACCENT_WASH : SyzweftDesign.ACCENT,
                        SyzweftDesign.RADIUS_SM, !saved));
                    Drawable di = SyzweftDesign.icon(activity,
                        saved ? R.drawable.chat_check : R.drawable.chat_download,
                        saved ? SyzweftDesign.ACCENT_BRIGHT : SyzweftDesign.ACTION_INK);
                    if (di != null) {
                        int sz = dp(activity, 14);
                        di.setBounds(0, 0, sz, sz);
                        saveBtn.setCompoundDrawables(di, null, null, null);
                        saveBtn.setCompoundDrawablePadding(dp(activity, 4));
                    }
                    SpringEngine.attachPress(saveBtn);
                    saveBtn.setOnClickListener(v -> {
                        SpringEngine.Haptics.tick(v);
                        dialog.dismiss();
                        host.onSaveAttachment(id, author, msgId, name);
                    });
                    row.addView(saveBtn);
                }
                if (DocumentReader.supports(file)) {
                    row.setOnClickListener(v -> {
                        SpringEngine.Haptics.tick(v);
                        resolvedCache.openDocument(id,m);
                    });
                }
                docsGroup.addView(row);
            }
            int totalFiles = counts[0] + counts[1] + counts[2];
            caption.setText(totalFiles == 0 ? "No files shared in this conversation yet."
                : totalFiles + (totalFiles == 1 ? " item in recent history" : " items in recent history"));
            if (count == 0) {
                LinearLayout empty = flatGroup(activity);
                empty.setGravity(Gravity.CENTER_HORIZONTAL);
                empty.setPadding(dp(activity, 20), dp(activity, 28), dp(activity, 20), dp(activity, 28));
                TextView et = new TextView(activity);
                SyzweftDesign.applyText(et, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
                et.setText(selected[0] == 0 ? "No photos yet" : selected[0] == 1 ? "No videos yet" : "No documents yet");
                empty.addView(et);
                TextView es = new TextView(activity);
                SyzweftDesign.applyText(es, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
                es.setText("Media shared in this chat appears here.");
                es.setPadding(0, dp(activity, 4), 0, 0);
                empty.addView(es);
                gallery.addView(empty);
            }
        };
        redraw[0].run();

        int earlier = page.optInt("end") - items.length();
        if (earlier > 0 || before != null) {
            LinearLayout nav = new LinearLayout(activity);
            nav.setOrientation(LinearLayout.HORIZONTAL);
            nav.setPadding(0, dp(activity, 14), 0, 0);
            if (earlier > 0) {
                Button prev = tonalButton(activity, "Earlier files");
                prev.setOnClickListener(v -> {
                    dialog.dismiss();
                    openSharedMedia(activity, id, contact, resolvedCache, savedAttachments, earlier, host);
                });
                nav.addView(prev, new LinearLayout.LayoutParams(0, -2, 1));
            }
            if (before != null) {
                Button latest = tonalButton(activity, "Latest files");
                latest.setOnClickListener(v -> {
                    dialog.dismiss();
                    openSharedMedia(activity, id, contact, resolvedCache, savedAttachments, null, host);
                });
                LinearLayout.LayoutParams lLp = new LinearLayout.LayoutParams(0, -2, 1);
                if (earlier > 0) lLp.setMarginStart(dp(activity, 8));
                nav.addView(latest, lLp);
            }
            body.addView(nav);
        }
    }

    static void openFindInChat(Activity activity, String target, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, "Find in chat",
            "Search messages and filenames", null, null, body);

        LinearLayout searchBar = new LinearLayout(activity);
        searchBar.setOrientation(LinearLayout.HORIZONTAL);
        searchBar.setGravity(Gravity.CENTER_VERTICAL);
        EditText query = styledField(activity, "Search messages…", InputType.TYPE_CLASS_TEXT, false);
        query.setFilters(new InputFilter[] { new InputFilter.LengthFilter(160) });
        searchBar.addView(query, new LinearLayout.LayoutParams(0, -2, 1));
        Button searchBtn = primaryButton(activity, "Search");
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, -2);
        sbLp.setMarginStart(dp(activity, 8));
        searchBar.addView(searchBtn, sbLp);
        body.addView(searchBar);

        TextView feedback = new TextView(activity);
        SyzweftDesign.applyText(feedback, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        feedback.setText("Enter a word or filename to search this conversation.");
        feedback.setPadding(dp(activity, 4), dp(activity, 12), dp(activity, 4), dp(activity, 8));
        body.addView(feedback);

        LinearLayout resultsBox = flatGroup(activity);
        body.addView(resultsBox);

        Runnable runSearch = () -> {
            String text = query.getText().toString().trim();
            if (text.isEmpty()) return;
            feedback.setText("Searching…");
            resultsBox.removeAllViews();
            searchBtn.setEnabled(false);
            new Thread(() -> {
                try {
                    JSONObject req = new JSONObject().put("action", "search_conversation")
                        .put("target", target).put("query", text);
                    JSONArray matches = new JSONArray(NativeTransfer.chatAction(req.toString()));
                    activity.runOnUiThread(() -> {
                        searchBtn.setEnabled(true);
                        if (!dialog.isShowing()) return;
                        if (matches.length() == 0) {
                            feedback.setText("No messages matched \"" + text + "\".");
                            return;
                        }
                        feedback.setText(matches.length() + (matches.length() == 1 ? " result" : " results"));
                        DateFormat dt = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
                        for (int i = 0; i < matches.length(); i++) {
                            JSONObject hit = matches.optJSONObject(i);
                            if (hit == null) continue;
                            if (i > 0) addInsetDivider(activity, resultsBox);
                            LinearLayout row = new LinearLayout(activity);
                            row.setOrientation(LinearLayout.VERTICAL);
                            row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
                            row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, SyzweftDesign.RADIUS_MD, false));
                            SpringEngine.attachPress(row);
                            TextView stamp = new TextView(activity);
                            SyzweftDesign.applyText(stamp, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, true);
                            stamp.setText(dt.format(new Date(hit.optLong("time") * 1000L)));
                            row.addView(stamp);
                            TextView excerpt = new TextView(activity);
                            SyzweftDesign.applyText(excerpt, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
                            excerpt.setText(hit.optString("text"));
                            excerpt.setMaxLines(3);
                            excerpt.setEllipsize(TextUtils.TruncateAt.END);
                            excerpt.setPadding(0, dp(activity, 3), 0, 0);
                            row.addView(excerpt);
                            row.setOnClickListener(v -> {
                                SpringEngine.Haptics.tick(v);
                                dialog.dismiss();
                                host.onJumpToQuote(hit);
                            });
                            resultsBox.addView(row);
                        }
                    });
                } catch (Exception err) {
                    activity.runOnUiThread(() -> {
                        searchBtn.setEnabled(true);
                        feedback.setText(err.getMessage());
                    });
                }
            }).start();
        };
        searchBtn.setOnClickListener(v -> runSearch.run());
        query.setImeOptions(android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH);
        query.setOnEditorActionListener((v, actionId, event) -> {
            runSearch.run();
            return true;
        });
    }

    private static View buildQrView(Activity activity, JSONObject matrix) {
        int width = matrix.optInt("width");
        String modules = matrix.optString("modules");
        View qr = new View(activity) {
            private final Paint ink = new Paint();

            @Override protected void onDraw(Canvas canvas) {
                canvas.drawColor(Color.WHITE);
                if (width <= 0) return;
                float unit = (float) Math.floor((double) getWidth() / (width + 8));
                float margin = (getWidth() - width * unit) / 2f;
                for (int i = 0; i < modules.length(); i++) {
                    if (modules.charAt(i) != '1') continue;
                    float left = margin + (i % width) * unit;
                    float top = margin + (i / width) * unit;
                    canvas.drawRect(left, top, left + unit, top + unit, ink);
                }
            }
        };
        qr.setContentDescription("Syzweft QR code");
        int size = Math.min(dp(activity, 216), activity.getResources().getDisplayMetrics().widthPixels - dp(activity, 96));
        LinearLayout.LayoutParams square = new LinearLayout.LayoutParams(size, size);
        square.gravity = Gravity.CENTER_HORIZONTAL;
        qr.setLayoutParams(square);
        return qr;
    }

    private static LinearLayout flatGroup(Activity activity) {
        LinearLayout g = new LinearLayout(activity);
        g.setOrientation(LinearLayout.VERTICAL);
        g.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_MD));
        return g;
    }

    private static void addInsetDivider(Activity activity, LinearLayout group) {
        View div = new View(activity);
        div.setBackgroundColor(SyzweftDesign.HAIRLINE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, 1);
        lp.setMarginStart(dp(activity, 14));
        group.addView(div, lp);
    }

    private static EditText styledField(Activity activity, String hint, int inputType, boolean multi) {
        EditText f = new EditText(activity);
        f.setHint(hint);
        f.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        f.setInputType(inputType);
        SyzweftDesign.applyText(f, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        f.setSaveEnabled(false);
        if (multi) {
            f.setMinLines(2);
            f.setMaxLines(4);
        } else {
            f.setSingleLine(true);
        }
        f.setMinHeight(dp(activity, SyzweftDesign.TOUCH_MIN));
        f.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
        f.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM));
        return f;
    }

    private static Button primaryButton(Activity activity, String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        SyzweftDesign.applyText(b, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ACTION_INK, false);
        b.setMinHeight(dp(activity, SyzweftDesign.TOUCH_MIN));
        b.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.ACCENT, SyzweftDesign.RADIUS_SM + 2, true));
        SpringEngine.attachPress(b);
        return b;
    }

    private static Button tonalButton(Activity activity, String text) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        SyzweftDesign.applyText(b, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
        b.setMinHeight(dp(activity, SyzweftDesign.TOUCH_MIN));
        b.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM + 2, false));
        SpringEngine.attachPress(b);
        return b;
    }

    private static int dp(Activity activity, int n) {
        return SyzweftDesign.dp(activity, n);
    }
}

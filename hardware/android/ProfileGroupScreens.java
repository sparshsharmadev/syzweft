package dev.syzweft.signingtest;

import android.app.Activity;
import android.app.Dialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.graphics.Color;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Switch;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Modular profile, group creation/management, and abuse reporting screens
 * adhering to SyzweftDesign AMOLED + Deep Crimson flat-grouped layouts.
 */
final class ProfileGroupScreens {
    interface Host {
        void onPickAvatarImage(Consumer<String> callback);
        void onShareInvite();
        void onOpenConversation(String target);
        void onStartCall(String target, boolean video);
        void onFindInChat(String target);
        void onOpenSharedMedia(String target);
        void onOpenContactProfile(String target);
        void onRefresh();
        void onFeedback(String message);
        void onBackToChats();
        void onEditTextSheet(String title, String hint, String initial, String saveLabel, Consumer<String> onSave);
        void onConfirmSheet(String title, String body, String confirmLabel, boolean danger, Runnable onConfirm);
        Dialog onBottomSheet(String title, LinearLayout body);
    }

    private ProfileGroupScreens() {}

    static void openMyProfile(Activity activity, String deviceId, JSONObject myProfile, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, "My profile",
            "Shared privately with connected contacts", null, null, body);

        final String[] draftAvatar = { myProfile == null ? "" : myProfile.optString("avatar") };
        LinearLayout hero = new LinearLayout(activity);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        hero.setPadding(dp(activity, 20), dp(activity, 22), dp(activity, 20), dp(activity, 18));

        FrameLayout avatarHost = new FrameLayout(activity);
        hero.addView(avatarHost, new LinearLayout.LayoutParams(dp(activity, 88), dp(activity, 88)));

        TextView display = new TextView(activity);
        SyzweftDesign.applyText(display, SyzweftDesign.HEADING, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        display.setGravity(Gravity.CENTER);
        display.setPadding(0, dp(activity, 12), 0, 0);
        hero.addView(display);
        TextView handlePreview = new TextView(activity);
        SyzweftDesign.applyText(handlePreview, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.ACCENT_BRIGHT, false);
        handlePreview.setGravity(Gravity.CENTER);
        handlePreview.setMinHeight(dp(activity, 44));
        handlePreview.setContentDescription("Copy handle");
        handlePreview.setOnClickListener(v -> {
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            if (cm != null) {
                cm.setPrimaryClip(ClipData.newPlainText("Handle", handlePreview.getText()));
                SpringEngine.Haptics.confirm(v);
                host.onFeedback("Handle copied");
            }
        });
        hero.addView(handlePreview);

        LinearLayout btnRow = new LinearLayout(activity);
        btnRow.setOrientation(LinearLayout.HORIZONTAL);
        btnRow.setGravity(Gravity.CENTER_HORIZONTAL);
        btnRow.setPadding(0, dp(activity, 14), 0, 0);
        Button pickBtn = tonalButton(activity, "Change photo", false);
        Button removeBtn = tonalButton(activity, "Remove", true);
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(-2, -2);
        rmLp.setMarginStart(dp(activity, 8));
        btnRow.addView(pickBtn);
        btnRow.addView(removeBtn, rmLp);
        hero.addView(btnRow);
        body.addView(hero);

        display.setText(myProfile == null ? "" : myProfile.optString("name"));
        Runnable renderHero = () -> {
            avatarHost.removeAllViews();
            String disp = display.getText().toString().trim();
            if (disp.isEmpty()) disp = "Me";
            avatarHost.addView(SyzweftDesign.avatar(activity, disp, deviceId, draftAvatar[0],
                88, SyzweftDesign.RADIUS_LG, true));
            removeBtn.setVisibility(draftAvatar[0] == null || draftAvatar[0].isEmpty() ? View.GONE : View.VISIBLE);
        };
        avatarHost.setOnClickListener(v -> pickBtn.performClick());
        avatarHost.setContentDescription("Choose profile photo");
        pickBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            host.onPickAvatarImage(uri -> {
                draftAvatar[0] = uri;
                renderHero.run();
            });
        });
        removeBtn.setOnClickListener(v -> {
            SpringEngine.Haptics.tick(v);
            draftAvatar[0] = "";
            renderHero.run();
        });

        addHeading(activity, body, "Identity");
        LinearLayout formGroup = flatGroup(activity);
        formGroup.setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14));
        EditText nameInput = addLabeledField(activity, formGroup, "Display name", "Your name",
            myProfile == null ? "" : myProfile.optString("name"),
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false);
        EditText handleInput = addLabeledField(activity, formGroup, "Username", "@username",
            myProfile == null ? "" : myProfile.optString("handle"),
            InputType.TYPE_CLASS_TEXT, false);
        boolean hosted = myProfile != null && !myProfile.optString("account_name").isEmpty();
        boolean secondary = myProfile != null && myProfile.optBoolean("secondary");
        if (hosted || secondary) {
            handleInput.setKeyListener(null);
            handleInput.setTextIsSelectable(true);
        }
        if (hosted && !secondary) {
            TextView sync = new TextView(activity);
            sync.setTextColor(SyzweftDesign.TEXT_SECONDARY);
            sync.setText(myProfile.optBoolean("profile_pending")
                ? "Encrypted profile upload pending. Check again before clearing data."
                : myProfile.optBoolean("discoverable")
                    ? "People can find you by your exact username."
                    : "Username search is off. Change it in Privacy.");
            formGroup.addView(sync);
        }
        EditText bioInput = addLabeledField(activity, formGroup, "About / Bio", "Write a short bio",
            myProfile == null ? "" : myProfile.optString("bio"),
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true);
        TextView count = new TextView(activity);
        SyzweftDesign.applyText(count, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, true);
        count.setPadding(0, dp(activity, 8), 0, 0);
        formGroup.addView(count);
        body.addView(formGroup);
        Runnable update = () -> {
            String name = nameInput.getText().toString().trim();
            String handle = handleInput.getText().toString().trim().replaceFirst("^@+", "");
            String bio = bioInput.getText().toString();
            display.setText(name.isEmpty() ? "Me" : name);
            handlePreview.setText("@" + handle);
            handlePreview.setVisibility(handle.isEmpty() ? View.GONE : View.VISIBLE);
            handlePreview.setContentDescription("Copy handle @" + handle);
            int length = bio.codePointCount(0, bio.length());
            count.setText(length + " / 160 · Visible to contacts");
            count.setTextColor(length > 160 ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_SECONDARY);
        };
        update.run();
        renderHero.run();
        android.text.TextWatcher preview = new android.text.TextWatcher() {
            public void beforeTextChanged(CharSequence text, int start, int before, int after) {}
            public void onTextChanged(CharSequence text, int start, int before, int after) {}
            public void afterTextChanged(android.text.Editable text) {
                update.run();
                if (text == nameInput.getText() && draftAvatar[0].isEmpty()) renderHero.run();
            }
        };
        nameInput.addTextChangedListener(preview);
        bioInput.addTextChangedListener(preview);
        handleInput.addTextChangedListener(preview);
        Button save = primaryButton(activity, "Save profile");
        LinearLayout.LayoutParams sLp = new LinearLayout.LayoutParams(-1, -2);
        sLp.topMargin = dp(activity, 16);
        body.addView(save, sLp);
        save.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            save.setEnabled(false);
            save.setText("Saving…");
            String n = nameInput.getText().toString().trim();
            String h = handleInput.getText().toString().trim();
            String b = bioInput.getText().toString().trim();
            String av = draftAvatar[0];
            new Thread(() -> {
                try {
                    JSONObject req = new JSONObject().put("action", "set_profile")
                        .put("name", n).put("handle", h).put("bio", b)
                        .put("avatar", av == null || av.isEmpty() ? JSONObject.NULL : av);
                    NativeTransfer.chatAction(req.toString());
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        dialog.dismiss();
                        host.onFeedback(hosted ? "Profile saved locally. Syncing…" : "Profile saved.");
                        host.onRefresh();
                    });
                } catch (Exception err) {
                    activity.runOnUiThread(() -> {
                        save.setEnabled(true);
                        save.setText("Save profile");
                        host.onFeedback(err.getMessage());
                    });
                }
            }).start();
        });

        if (deviceId != null && !deviceId.isEmpty()) {
            addHeading(activity, body, "Device Identity");
            LinearLayout idGroup = flatGroup(activity);
            idGroup.setPadding(dp(activity, 14), dp(activity, 14), dp(activity, 14), dp(activity, 14));
            TextView hex = new TextView(activity);
            SyzweftDesign.applyText(hex, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, true);
            hex.setTypeface(SyzweftDesign.MONO);
            hex.setTextIsSelectable(true);
            hex.setText(deviceId);
            idGroup.addView(hex);

            LinearLayout idBtns = new LinearLayout(activity);
            idBtns.setOrientation(LinearLayout.HORIZONTAL);
            idBtns.setPadding(0, dp(activity, 12), 0, 0);
            Button copyBtn = tonalButton(activity, "Copy ID", false);
            copyBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
                if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Device ID", deviceId));
                host.onFeedback("Device ID copied.");
            });
            idBtns.addView(copyBtn, new LinearLayout.LayoutParams(0, -2, 1));
            Button qrBtn = tonalButton(activity, "Share invite QR", false);
            qrBtn.setOnClickListener(v -> {
                SpringEngine.Haptics.click(v);
                dialog.dismiss();
                host.onShareInvite();
            });
            LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(0, -2, 1);
            qrLp.setMarginStart(dp(activity, 8));
            idBtns.addView(qrBtn, qrLp);
            idGroup.addView(idBtns);
            body.addView(idGroup);
        }
    }

    static void openContactProfile(Activity activity, String id, JSONObject summary, boolean hasPeer,
            String activePeer, Host host) {
        if (id == null || id.isEmpty()) return;
        String display = summary != null ? summary.optString("label")
            : (id.length() > 12 ? "New contact" : id);
        String remoteName = summary == null ? "" : summary.optString("remote_name").trim();
        String handle = summary == null ? "" : summary.optString("handle").trim();
        String bio = summary == null ? "" : summary.optString("bio").trim();
        String avatar = summary == null ? "" : summary.optString("avatar");
        boolean muted = summary != null && summary.optBoolean("muted");
        boolean blocked = summary != null && summary.optBoolean("blocked");

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, display,
            blocked ? "Blocked contact" : "End-to-end encrypted contact", null, null, body);

        LinearLayout hero = new LinearLayout(activity);
        hero.setOrientation(LinearLayout.VERTICAL);
        hero.setGravity(Gravity.CENTER_HORIZONTAL);
        hero.setBackground(SyzweftDesign.surface(activity, SyzweftDesign.SURFACE_CARD, SyzweftDesign.RADIUS_LG));
        hero.setPadding(dp(activity, 20), dp(activity, 22), dp(activity, 20), dp(activity, 18));
        hero.addView(SyzweftDesign.avatar(activity, display, id, avatar, 84, SyzweftDesign.RADIUS_LG, false));

        TextView nameTv = new TextView(activity);
        SyzweftDesign.applyText(nameTv, SyzweftDesign.TITLE, SyzweftDesign.BOLD, SyzweftDesign.TEXT_PRIMARY, false);
        nameTv.setGravity(Gravity.CENTER);
        nameTv.setPadding(0, dp(activity, 12), 0, 0);
        nameTv.setText(display);
        hero.addView(nameTv);

        if (!remoteName.isEmpty() && !remoteName.equals(display)) {
            TextView rm = new TextView(activity);
            SyzweftDesign.applyText(rm, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            rm.setText("Profile name: " + remoteName);
            rm.setPadding(0, dp(activity, 2), 0, 0);
            hero.addView(rm);
        }
        if (!handle.isEmpty()) {
            TextView hTv = new TextView(activity);
            SyzweftDesign.applyText(hTv, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.ACCENT_BRIGHT, false);
            hTv.setText(handle);
            hTv.setPadding(0, dp(activity, 4), 0, 0);
            hero.addView(hTv);
        }
        if (!bio.isEmpty()) {
            TextView bioTv = new TextView(activity);
            SyzweftDesign.applyText(bioTv, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
            bioTv.setGravity(Gravity.CENTER);
            bioTv.setText(bio);
            bioTv.setPadding(dp(activity, 8), dp(activity, 10), dp(activity, 8), 0);
            hero.addView(bioTv);
        }

        LinearLayout quickRow = new LinearLayout(activity);
        quickRow.setOrientation(LinearLayout.HORIZONTAL);
        quickRow.setPadding(0, dp(activity, 4), 0, 0);
        if (!blocked) {
            quickRow.addView(ChatChrome.quickAction(activity, R.drawable.chat_phone, "Voice", () -> {
                dialog.dismiss();
                host.onOpenConversation(id);
                host.onStartCall(id, false);
            }), new LinearLayout.LayoutParams(0, -2, 1));
            quickRow.addView(ChatChrome.quickAction(activity, R.drawable.chat_video, "Video", () -> {
                dialog.dismiss();
                host.onOpenConversation(id);
                host.onStartCall(id, true);
            }), new LinearLayout.LayoutParams(0, -2, 1));
        }
        quickRow.addView(ChatChrome.quickAction(activity, R.drawable.chat_search, "Search", () -> {
            dialog.dismiss();
            host.onOpenConversation(id);
            host.onFindInChat(id);
        }), new LinearLayout.LayoutParams(0, -2, 1));
        quickRow.addView(ChatChrome.quickAction(activity, muted ? R.drawable.chat_bell : R.drawable.chat_mute,
            muted ? "Unmute" : "Mute", () -> runAction(() -> {
                NativeTransfer.chatAction(new JSONObject().put("action", "set_muted")
                    .put("target", id).put("muted", !muted).toString());
            }, () -> {
                dialog.dismiss();
                host.onRefresh();
                host.onOpenContactProfile(id);
            }, host::onFeedback, activity)), new LinearLayout.LayoutParams(0, -2, 1));
        body.addView(hero);
        body.addView(quickRow, new LinearLayout.LayoutParams(-1, -2));

        addHeading(activity, body, "Contact Details");
        LinearLayout infoGroup = flatGroup(activity);
        boolean addedInfo = false;
        if (hasPeer) {
            addedInfo = true;
            addActionRow(activity, infoGroup, R.drawable.chat_edit, "Edit nickname", "Current: " + display, false, () -> {
                dialog.dismiss();
                host.onEditTextSheet("Rename contact", "Display name", display, "Save", labelText ->
                    runAction(() -> NativeTransfer.chatAction(new JSONObject().put("action", "rename")
                        .put("peer", id).put("label", labelText).toString()),
                        host::onRefresh, host::onFeedback, activity));
            });
        }
        if (summary != null) {
            if (addedInfo) addInsetDivider(activity, infoGroup);
            addedInfo = true;
            addActionRow(activity, infoGroup, R.drawable.chat_files, "Shared media", "Photos, videos and documents", false, () -> {
                dialog.dismiss();
                host.onOpenSharedMedia(id);
            });
        }
        if (addedInfo) addInsetDivider(activity, infoGroup);
        String shortHex = id.length() > 16 ? id.substring(0, 12) + "…" + id.substring(id.length() - 8) : id;
        addActionRow(activity, infoGroup, R.drawable.chat_copy, "Device ID", shortHex + " · Tap to copy", false, () -> {
            ClipboardManager cm = activity.getSystemService(ClipboardManager.class);
            if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("Contact ID", id));
            host.onFeedback("Contact Device ID copied.");
        });
        body.addView(infoGroup);

        addHeading(activity, body, "Safety & Actions");
        LinearLayout safetyGroup = flatGroup(activity);
        addActionRow(activity, safetyGroup, R.drawable.chat_chats, "Clear chat history", "Remove messages on this device", true, () ->
            host.onConfirmSheet("Clear chat history?", "Delete all local messages with " + display + "?",
                "Clear", true, () -> runAction(() -> NativeTransfer.chatAction(
                    new JSONObject().put("action", "clear_chat").put("target", id).toString()),
                    () -> { dialog.dismiss(); host.onRefresh(); }, host::onFeedback, activity)));
        addInsetDivider(activity, safetyGroup);
        addActionRow(activity, safetyGroup, R.drawable.chat_block, blocked ? "Unblock " + display : "Block " + display,
            blocked ? "Resume incoming messages and calls" : "Stop messages, calls and typing", !blocked, () ->
                runAction(() -> NativeTransfer.chatAction(new JSONObject().put("action", "set_blocked")
                    .put("peer", id).put("blocked", !blocked).toString()),
                    () -> { dialog.dismiss(); host.onRefresh(); }, host::onFeedback, activity));
        addInsetDivider(activity, safetyGroup);
        addActionRow(activity, safetyGroup, R.drawable.chat_flag, "Report " + display, "Log a safety report and optionally block", true, () -> {
            dialog.dismiss();
            openReportSheet(activity, id, display, host);
        });
        addInsetDivider(activity, safetyGroup);
        addActionRow(activity, safetyGroup, R.drawable.chat_close, "Delete contact", "Remove contact keys and local history", true, () ->
            host.onConfirmSheet("Delete " + display + "?",
                "Removes contact keys and all conversation history from this device.",
                "Delete", true, () -> runAction(() -> NativeTransfer.chatAction(
                    new JSONObject().put("action", "delete_contact").put("target", id).toString()),
                    () -> {
                        dialog.dismiss();
                        if (id.equals(activePeer)) host.onBackToChats();
                        host.onRefresh();
                    }, host::onFeedback, activity)));
        body.addView(safetyGroup);
    }

    static void openCreateGroup(Activity activity, List<JSONObject> contacts, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, "New group",
            "End-to-end encrypted group chat", null, null, body);

        EditText name = styledField(activity, "Group name",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS, false);
        body.addView(name, new LinearLayout.LayoutParams(-1, -2));

        TextView hint = new TextView(activity);
        hint.setId(R.id.szw_group_error);
        SyzweftDesign.applyText(hint, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        hint.setText("Choose at least two contacts");
        hint.setPadding(dp(activity, 4), dp(activity, 12), dp(activity, 4), dp(activity, 8));
        body.addView(hint);

        LinearLayout group = flatGroup(activity);
        Map<android.widget.CheckBox, String> choices = new LinkedHashMap<>();
        int rowCount = 0;
        for (JSONObject item : contacts) {
            if (item == null || item.optBoolean("is_self") || item.has("members") || item.optBoolean("blocked")) continue;
            if (rowCount++ > 0) addInsetDivider(activity, group);
            String cid = item.optString("id");
            String cname = item.optString("label");
            LinearLayout r = new LinearLayout(activity);
            r.setOrientation(LinearLayout.HORIZONTAL);
            r.setGravity(Gravity.CENTER_VERTICAL);
            r.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 12), dp(activity, 10));
            r.addView(SyzweftDesign.avatar(activity, cname, cid, item.optString("avatar"), 40, SyzweftDesign.RADIUS_AVATAR, false));
            TextView lbl = new TextView(activity);
            SyzweftDesign.applyText(lbl, SyzweftDesign.BODY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
            lbl.setText(cname);
            lbl.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
            r.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));
            android.widget.CheckBox toggle = new android.widget.CheckBox(activity);
            toggle.setContentDescription(cname);
            toggle.setButtonTintList(android.content.res.ColorStateList.valueOf(SyzweftDesign.ACCENT_BRIGHT));
            r.addView(toggle);
            r.setOnClickListener(v -> toggle.performClick());
            choices.put(toggle, cid);
            toggle.setOnCheckedChangeListener((button, checked) -> {
                int count = 0;
                for (android.widget.CheckBox choice : choices.keySet()) if (choice.isChecked()) count++;
                hint.setTextColor(SyzweftDesign.TEXT_SECONDARY);
                hint.setText(count+" selected  ·  Choose at least 2");
                SpringEngine.Haptics.tick(button);
            });
            group.addView(r);
        }

        if (choices.size() < 2) {
            dialog.dismiss();
            host.onFeedback("Add at least two contacts to start a group.");
            return;
        }
        body.addView(group, new LinearLayout.LayoutParams(-1, -2));

        Button create = primaryButton(activity, "Create group");
        create.setId(R.id.szw_group_create_submit);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(-1, -2);
        cLp.topMargin = dp(activity, 16);
        body.addView(create, cLp);

        create.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            JSONArray members = new JSONArray();
            choices.forEach((opt, member) -> { if (opt.isChecked()) members.put(member); });
            String labelText = name.getText().toString().trim();
            if (labelText.isEmpty()) {
                SpringEngine.Haptics.reject(v);
                hint.setTextColor(SyzweftDesign.STATE_ERROR);
                hint.setText("Enter a group name.");
                return;
            }
            if (members.length() < 2) {
                SpringEngine.Haptics.reject(v);
                hint.setTextColor(SyzweftDesign.STATE_ERROR);
                hint.setText("Select at least 2 members.");
                return;
            }
            create.setEnabled(false);
            new Thread(() -> {
                try {
                    JSONObject req = new JSONObject().put("action", "create_group")
                        .put("label", labelText).put("members", members);
                    JSONObject res = new JSONObject(NativeTransfer.chatAction(req.toString()));
                    activity.runOnUiThread(() -> {
                        if (activity.isDestroyed()) return;
                        dialog.dismiss();
                        host.onOpenConversation(res.optString("group"));
                        host.onFeedback("Group created. Invitations sync when members are reachable.");
                        host.onRefresh();
                    });
                } catch (Exception err) {
                    activity.runOnUiThread(() -> {
                        create.setEnabled(true);
                        hint.setTextColor(SyzweftDesign.STATE_ERROR);
                        hint.setText(err.getMessage());
                    });
                }
            }).start();
        });
    }

    static void openGroupDetails(Activity activity, String groupId, JSONObject details, Host host) {
        long revision = details.optLong("revision");
        String role = details.optString("role");
        boolean owner = "owner".equals(role);
        boolean admin = "admin".equals(role);

        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = ChatChrome.page(activity, details.optString("label"),
            roleLabel(role) + "  ·  " + details.optJSONArray("members").length() + " members", null, null, body);
        LinearLayout shortcuts = flatGroup(activity);
        shortcuts.setOrientation(LinearLayout.HORIZONTAL);
        shortcuts.addView(ChatChrome.quickAction(activity,R.drawable.chat_preview_photo,"Media",()->{
            dialog.dismiss(); host.onOpenSharedMedia(groupId);
        }),new LinearLayout.LayoutParams(0,-2,1));
        shortcuts.addView(ChatChrome.quickAction(activity,R.drawable.chat_search,"Search",()->{
            dialog.dismiss(); host.onFindInChat(groupId);
        }),new LinearLayout.LayoutParams(0,-2,1));
        body.addView(shortcuts);

        TextView feedback = new TextView(activity);
        SyzweftDesign.applyText(feedback, SyzweftDesign.SECONDARY, SyzweftDesign.MEDIUM, SyzweftDesign.STATE_ERROR, false);
        feedback.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(feedback);

        if (owner || admin) {
            shortcuts.addView(ChatChrome.quickAction(activity,R.drawable.chat_edit,"Rename",()->
                host.onEditTextSheet("Rename group","Group name",details.optString("label"),"Save",
                    name -> submitGroupChange(activity,dialog,feedback,groupId,revision,host,"rename","label",name.trim()))),
                new LinearLayout.LayoutParams(0,-2,1));
        }

        addHeading(activity, body, "Members");
        LinearLayout membersGroup = flatGroup(activity);
        JSONArray members = details.optJSONArray("members");
        if (members != null) {
            for (int i = 0; i < members.length(); i++) {
                JSONObject member = members.optJSONObject(i);
                if (member == null) continue;
                if (i > 0) addInsetDivider(activity, membersGroup);
                String mName = member.optString("label");
                String mRole = member.optString("role");
                String mId = member.optString("id");
                boolean self = member.optBoolean("is_self");

                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(activity, 14), dp(activity, 12), dp(activity, 14), dp(activity, 12));
                row.addView(SyzweftDesign.avatar(activity, mName, mId, member.optString("avatar"),
                    40, SyzweftDesign.RADIUS_AVATAR, self));

                LinearLayout col = new LinearLayout(activity);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
                TextView l = new TextView(activity);
                SyzweftDesign.applyText(l, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.TEXT_PRIMARY, false);
                l.setSingleLine(true);
                l.setEllipsize(TextUtils.TruncateAt.END);
                l.setText(mName + (self ? " (you)" : ""));
                col.addView(l);
                TextView r = new TextView(activity);
                SyzweftDesign.applyText(r, SyzweftDesign.CAPTION, SyzweftDesign.REGULAR,
                    "owner".equals(mRole) ? SyzweftDesign.ACCENT_BRIGHT : SyzweftDesign.TEXT_SECONDARY, false);
                r.setText(roleLabel(mRole));
                col.addView(r);
                row.addView(col, new LinearLayout.LayoutParams(0, -2, 1));
                if (!self) {
                    row.setBackground(SyzweftDesign.pressable(activity, Color.TRANSPARENT, 0, false));
                    row.setOnClickListener(v -> {
                        dialog.dismiss();
                        host.onOpenContactProfile(mId);
                    });
                }
                membersGroup.addView(row);

                if (!self && !"owner".equals(mRole) && (owner || (admin && "member".equals(mRole)))) {
                    ImageView more = new ImageView(activity);
                    more.setImageDrawable(SyzweftDesign.icon(activity,R.drawable.chat_more,SyzweftDesign.TEXT_SECONDARY));
                    more.setContentDescription("Manage "+mName);
                    more.setBackground(SyzweftDesign.pressable(activity,Color.TRANSPARENT,24,false));
                    SpringEngine.attachPress(more);
                    row.addView(more,new LinearLayout.LayoutParams(dp(activity,44),dp(activity,44)));
                    more.setOnClickListener(v -> {
                        SpringEngine.Haptics.tick(v);
                        LinearLayout ops = new LinearLayout(activity);
                        ops.setOrientation(LinearLayout.VERTICAL);
                        Dialog menu=host.onBottomSheet(mName,ops);
                        if(owner){
                            boolean promote=!"admin".equals(mRole);
                            addActionRow(activity,ops,R.drawable.chat_shield,promote?"Make admin":"Remove admin",
                                "Change member permissions",false,()->{
                                    menu.dismiss();
                                    submitGroupChange(activity,dialog,feedback,groupId,revision,host,
                                        "set_admin","member",mId,"enabled",Boolean.toString(promote));
                                });
                        }
                        addActionRow(activity,ops,R.drawable.chat_delete,"Remove member","Remove from this group",true,()->{
                            menu.dismiss();
                            host.onConfirmSheet("Remove member?","Remove "+mName+" from this group?","Remove",true,
                                ()->submitGroupChange(activity,dialog,feedback,groupId,revision,host,"remove","member",mId));
                        });
                    });
                }
            }
        }
        body.addView(membersGroup);

        // Selectable candidate rows with avatars (replaces legacy Spinner)
        JSONArray candidates = details.optJSONArray("add_candidates");
        if (candidates != null && candidates.length() > 0) {
            LinearLayout addGroup = flatGroup(activity);
            addGroup.setVisibility(View.GONE);
            LinearLayout invite = flatGroup(activity);
            addActionRow(activity,invite,R.drawable.chat_person,"Add members",
                candidates.length()+" available", false,()->{
                    addGroup.setVisibility(addGroup.getVisibility()==View.VISIBLE?View.GONE:View.VISIBLE);
                });
            body.addView(invite);
            for (int i = 0; i < candidates.length(); i++) {
                JSONObject cand = candidates.optJSONObject(i);
                if (cand == null) continue;
                if (i > 0) addInsetDivider(activity, addGroup);
                String cid = cand.optString("id");
                String clabel = cand.optString("label");
                LinearLayout row = new LinearLayout(activity);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(activity, 14), dp(activity, 10), dp(activity, 14), dp(activity, 10));
                row.addView(SyzweftDesign.avatar(activity, clabel, cid, cand.optString("avatar"),
                    38, SyzweftDesign.RADIUS_AVATAR, false));
                TextView lbl = new TextView(activity);
                SyzweftDesign.applyText(lbl, SyzweftDesign.BODY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
                lbl.setText(clabel);
                lbl.setPadding(dp(activity, 12), 0, dp(activity, 8), 0);
                row.addView(lbl, new LinearLayout.LayoutParams(0, -2, 1));
                TextView addBtn = miniChip(activity, "Add", false);
                addBtn.setOnClickListener(v -> submitGroupChange(activity, dialog, feedback, groupId,
                    revision, host, "add", "member", cid));
                row.addView(addBtn);
                addGroup.addView(row);
            }
            body.addView(addGroup);
        }

        addHeading(activity, body, "Conversation");
        LinearLayout opsGroup = flatGroup(activity);
        addActionRow(activity, opsGroup, R.drawable.chat_chats, "Clear chat history",
            "Remove messages on this device", true, () ->
                host.onConfirmSheet("Clear group history?", "Delete all local messages in this group on this device?",
                    "Clear", true, () -> runAction(() -> NativeTransfer.chatAction(
                        new JSONObject().put("action", "clear_chat").put("target", groupId).toString()),
                        () -> { dialog.dismiss(); host.onRefresh(); }, host::onFeedback, activity)));
        if ("member".equals(role) || admin) {
            addInsetDivider(activity, opsGroup);
            addActionRow(activity, opsGroup, R.drawable.chat_back, "Leave group",
                "Stop receiving group messages", true, () ->
                    host.onConfirmSheet("Leave this group?", "Stop receiving messages in this group?",
                        "Leave", true, () -> submitGroupChange(activity, dialog, feedback, groupId, revision, host, "leave")));
        }
        addInsetDivider(activity,opsGroup);
        addActionRow(activity,opsGroup,R.drawable.chat_delete,"Delete group here",
            "Remove this group from this device",true,()->
                host.onConfirmSheet("Delete group on this device?",
                    "This removes the local chat, files and call history. Other members keep their copies. This does not leave or disband the group.",
                    "Delete",true,()->runAction(()->NativeTransfer.chatAction(new JSONObject()
                        .put("action","delete_contact").put("target",groupId).toString()),
                        ()->{dialog.dismiss();host.onBackToChats();host.onRefresh();},host::onFeedback,activity)));
        body.addView(opsGroup);
    }

    static void openReportSheet(Activity activity, String target, String labelText, Host host) {
        LinearLayout body = new LinearLayout(activity);
        body.setOrientation(LinearLayout.VERTICAL);
        Dialog dialog = host.onBottomSheet("Report " + labelText, body);

        TextView info = new TextView(activity);
        SyzweftDesign.applyText(info, SyzweftDesign.SECONDARY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_SECONDARY, false);
        info.setText("Reports are stored locally on this device. You can also block and clear this conversation.");
        info.setPadding(0, 0, 0, dp(activity, 12));
        body.addView(info);

        String[] reasons = { "Spam", "Harassment", "Impersonation", "Abuse" };
        final String[] picked = { reasons[0] };
        LinearLayout chips = new LinearLayout(activity);
        chips.setOrientation(LinearLayout.HORIZONTAL);
        chips.setPadding(0, 0, 0, dp(activity, 12));
        TextView[] chipViews = new TextView[reasons.length];
        Runnable syncChips = () -> {
            for (int i = 0; i < reasons.length; i++) {
                boolean active = reasons[i].equals(picked[0]);
                SyzweftDesign.applyText(chipViews[i], SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
                    active ? SyzweftDesign.ON_BUBBLE : SyzweftDesign.TEXT_SECONDARY, false);
                chipViews[i].setBackground(SyzweftDesign.pressable(activity,
                    active ? SyzweftDesign.ACCENT_WASH : SyzweftDesign.SURFACE_ELEVATED,
                    SyzweftDesign.RADIUS_SM, false));
            }
        };
        for (int i = 0; i < reasons.length; i++) {
            final String r = reasons[i];
            TextView tv = new TextView(activity);
            tv.setText(r);
            tv.setGravity(Gravity.CENTER);
            tv.setMinHeight(dp(activity, 40));
            tv.setPadding(dp(activity, 4), 0, dp(activity, 4), 0);
            SpringEngine.attachPress(tv);
            tv.setOnClickListener(v -> {
                SpringEngine.Haptics.tick(v);
                picked[0] = r;
                syncChips.run();
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(activity, 40), 1);
            if (i > 0) lp.setMarginStart(dp(activity, 6));
            chips.addView(tv, lp);
            chipViews[i] = tv;
        }
        syncChips.run();
        body.addView(chips);

        EditText note = styledField(activity, "Additional details (optional)",
            InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE, true);
        body.addView(note, new LinearLayout.LayoutParams(-1, -2));

        LinearLayout blockRow = new LinearLayout(activity);
        blockRow.setOrientation(LinearLayout.HORIZONTAL);
        blockRow.setGravity(Gravity.CENTER_VERTICAL);
        blockRow.setPadding(0, dp(activity, 12), 0, dp(activity, 14));
        TextView blkLbl = new TextView(activity);
        SyzweftDesign.applyText(blkLbl, SyzweftDesign.BODY, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_PRIMARY, false);
        blkLbl.setText("Block & remove conversation");
        blockRow.addView(blkLbl, new LinearLayout.LayoutParams(0, -2, 1));
        Switch blkSwitch = ChatChrome.styledSwitch(activity, "Block and delete", target.length() == 64);
        blockRow.addView(blkSwitch);
        blockRow.setOnClickListener(v -> blkSwitch.performClick());
        body.addView(blockRow);

        Button submit = new Button(activity);
        submit.setText("Submit report");
        submit.setAllCaps(false);
        submit.setStateListAnimator(null);
        SyzweftDesign.applyText(submit, SyzweftDesign.BODY, SyzweftDesign.SEMIBOLD, SyzweftDesign.ON_BUBBLE, false);
        submit.setMinHeight(dp(activity, SyzweftDesign.TOUCH_MIN));
        submit.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.STATE_ERROR, SyzweftDesign.RADIUS_SM + 2, true));
        SpringEngine.attachPress(submit);
        submit.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            submit.setEnabled(false);
            boolean blockAndDel = blkSwitch.isChecked();
            String n = note.getText().toString().trim();
            runAction(() -> NativeTransfer.chatAction(new JSONObject().put("action", "report_contact")
                .put("target", target).put("reason", picked[0]).put("note", n)
                .put("block_and_delete", blockAndDel).toString()), () -> {
                dialog.dismiss();
                if (blockAndDel) host.onBackToChats();
                host.onFeedback("Report submitted.");
                host.onRefresh();
            }, err -> {
                submit.setEnabled(true);
                host.onFeedback(err);
            }, activity);
        });
        body.addView(submit, new LinearLayout.LayoutParams(-1, -2));
    }

    private static void submitGroupChange(Activity activity, Dialog dialog, TextView feedback, String group,
            long revision, Host host, String type, String... fields) {
        if (Boolean.TRUE.equals(feedback.getTag())) return;
        feedback.setTag(true);
        feedback.setTextColor(SyzweftDesign.TEXT_SECONDARY);
        feedback.setText("Saving group change…");
        new Thread(() -> {
            try {
                JSONObject edit = new JSONObject().put("type", type);
                for (int i = 0; i < fields.length; i += 2) {
                    if ("enabled".equals(fields[i])) edit.put(fields[i], Boolean.parseBoolean(fields[i + 1]));
                    else edit.put(fields[i], fields[i + 1]);
                }
                JSONObject req = new JSONObject().put("action", "manage_group")
                    .put("group", group).put("revision", revision).put("change", edit);
                NativeTransfer.chatAction(req.toString());
                activity.runOnUiThread(() -> {
                    if (activity.isDestroyed()) return;
                    dialog.dismiss();
                    host.onFeedback("Group change saved. Members sync when reachable.");
                    host.onRefresh();
                });
            } catch (Exception err) {
                activity.runOnUiThread(() -> {
                    feedback.setTag(false);
                    feedback.setTextColor(SyzweftDesign.STATE_ERROR);
                    feedback.setText(err.getMessage());
                });
            }
        }).start();
    }

    private interface CheckedOp { void run() throws Exception; }

    private static void runAction(CheckedOp op, Runnable ok, Consumer<String> err, Activity activity) {
        new Thread(() -> {
            try {
                op.run();
                activity.runOnUiThread(() -> { if (!activity.isDestroyed()) ok.run(); });
            } catch (Exception ex) {
                activity.runOnUiThread(() -> {
                    if (!activity.isDestroyed()) err.accept(ex.getMessage() == null ? "Action failed." : ex.getMessage());
                });
            }
        }).start();
    }

    private static TextView miniChip(Activity activity, String label, boolean danger) {
        TextView chip = new TextView(activity);
        SyzweftDesign.applyText(chip, SyzweftDesign.CAPTION, SyzweftDesign.SEMIBOLD,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
        chip.setText(label);
        chip.setGravity(Gravity.CENTER);
        chip.setMinHeight(dp(activity, 34));
        chip.setPadding(dp(activity, 12), dp(activity, 6), dp(activity, 12), dp(activity, 6));
        chip.setBackground(SyzweftDesign.pressable(activity,
            danger ? SyzweftDesign.ACCENT_WASH : SyzweftDesign.SURFACE_ELEVATED,
            SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(chip);
        return chip;
    }

    private static String roleLabel(String role) {
        if ("owner".equals(role)) return "Owner";
        if ("admin".equals(role)) return "Admin";
        if ("former_member".equals(role)) return "Former member";
        return "Member";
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

    private static void addActionRow(Activity activity, LinearLayout group, int iconRes,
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
        row.setOnClickListener(v -> {
            SpringEngine.Haptics.click(v);
            onClick.run();
        });
        group.addView(row);
    }

    private static EditText addLabeledField(Activity activity, LinearLayout parent, String label, String hint,
            String initial, int inputType, boolean multi) {
        TextView lbl = new TextView(activity);
        SyzweftDesign.applyText(lbl, SyzweftDesign.CAPTION, SyzweftDesign.MEDIUM, SyzweftDesign.TEXT_SECONDARY, false);
        lbl.setText(label);
        lbl.setPadding(0, parent.getChildCount() > 0 ? dp(activity, 12) : 0, 0, dp(activity, 6));
        parent.addView(lbl);
        EditText f = styledField(activity, hint, inputType, multi);
        f.setText(initial == null ? "" : initial);
        parent.addView(f, new LinearLayout.LayoutParams(-1, -2));
        return f;
    }

    private static EditText styledField(Activity activity, String hint, int inputType, boolean multi) {
        EditText f = new EditText(activity);
        f.setHint(hint);
        f.setHintTextColor(SyzweftDesign.TEXT_TERTIARY);
        SyzweftDesign.applyText(f, SyzweftDesign.BODY, SyzweftDesign.REGULAR, SyzweftDesign.TEXT_PRIMARY, false);
        f.setInputType(inputType);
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

    private static Button tonalButton(Activity activity, String text, boolean danger) {
        Button b = new Button(activity);
        b.setText(text);
        b.setAllCaps(false);
        b.setStateListAnimator(null);
        SyzweftDesign.applyText(b, SyzweftDesign.SECONDARY, SyzweftDesign.SEMIBOLD,
            danger ? SyzweftDesign.STATE_ERROR : SyzweftDesign.TEXT_PRIMARY, false);
        b.setMinHeight(dp(activity, 40));
        b.setPadding(dp(activity, 14), 0, dp(activity, 14), 0);
        b.setBackground(SyzweftDesign.pressable(activity, SyzweftDesign.SURFACE_ELEVATED, SyzweftDesign.RADIUS_SM, false));
        SpringEngine.attachPress(b);
        return b;
    }

    private static int dp(Activity activity, int n) {
        return SyzweftDesign.dp(activity, n);
    }
}

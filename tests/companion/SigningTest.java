package dev.syzweft.signingtest;

import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import java.nio.charset.StandardCharsets;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONObject;

// Install only with SYZWEFT_E2E=1. The desktop test supplies the QR pixels.
public class SigningTest extends Instrumentation {
    public void onCreate(Bundle args) { super.onCreate(args); start(); }
    public void onStart() {
        Bundle result = new Bundle();
        try {
            Context context = getTargetContext();
            if (!"dev.syzweft.e2etest".equals(context.getPackageName())) throw new IllegalStateException();
            NativeTransfer.initialize(context);
            String state = new File(context.getFilesDir(), "test-chat").getPath();
            JSONObject snapshot = new JSONObject(NativeTransfer.chatStart(state, "temporary chat password", true, ""));
            String peer = snapshot.getString("device_id");
            File invite=new File(context.getFilesDir(),"contact");
            if(invite.exists()){
                NativeTransfer.chatAction(new JSONObject().put("action","pair").put("label","Call test")
                    .put("invite", new String(Files.readAllBytes(invite.toPath()),java.nio.charset.StandardCharsets.UTF_8)).toString());
            }
            byte[] pixels = Files.readAllBytes(new File(context.getFilesDir(), "qr").toPath());
            int side = (int)Math.sqrt(pixels.length);
            String link = NativeTransfer.scanInvite(pixels, side, side, false);
            if (link == null) throw new Exception("Could not scan code");
            JSONObject approval = new JSONObject(NativeTransfer.chatDesktop(state, link));
            if (!"connected".equals(approval.optString("status"))) throw new Exception(approval.toString());
            for (int i = 1; i <= 3; i++) {
                File source = new File(context.getFilesDir(), "phone-" + i + ".txt");
                Files.write(source.toPath(), ("phone payload " + i).getBytes(StandardCharsets.UTF_8));
                try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)) {
                    NativeTransfer.chatAttach(peer, source.getName(), fd.getFd());
                }
                Files.delete(source.toPath());
            }
            File synced = new File(context.getFilesDir(), "synced");
            for (int i=0; i<200 && !synced.exists(); i++) Thread.sleep(200);
            if (!synced.exists()) throw new Exception("Initial sync timed out");
            // Both Activity.finish and onTaskRemoved can run for a single swipe.
            ChatActivity.backgroundAfterExit(context);
            ChatActivity.backgroundAfterExit(context);
            for (int i=0; i<50; i++) {
                Thread.sleep(100);
                try {
                    NativeTransfer.chatAction("{\"action\":\"snapshot\"}");
                } catch (IllegalStateException locked) {
                    break;
                }
            }
            assertLocked();
            new File(context.getFilesDir(), "background").createNewFile();
            File sent = new File(context.getFilesDir(), "desktop-sent");
            for (int i=0; i<100 && !sent.exists(); i++) Thread.sleep(300);
            if (!sent.exists()) throw new Exception("Desktop did not send during exit");
            try {
                NativeTransfer.chatStart(state, "incorrect password", true, "");
                throw new Exception("Wrong password unlocked background session");
            } catch (IllegalStateException expected) { assertLocked(); }
            JSONObject reopened = new JSONObject(NativeTransfer.chatStart(state, "temporary chat password", true, ""));
            if (!peer.equals(reopened.getString("device_id"))) throw new Exception("Identity changed");
            for (int i = 0; i < 100; i++) {
                Thread.sleep(300);
                String page = NativeTransfer.chatAction(new JSONObject().put("action","conversation").put("peer",peer).toString());
                if (page.contains("from desktop") && page.contains("desktop.txt")) {
                    org.json.JSONArray messages = new JSONObject(page).getJSONArray("messages");
                    boolean verified = false;
                    for (int j = 0; j < messages.length(); j++) {
                        JSONObject message = messages.getJSONObject(j);
                        JSONObject file = message.optJSONObject("attachment");
                        if (file == null || !"desktop.txt".equals(file.optString("name"))) continue;
                        String id = message.getString("id");
                        if (!new File(state, "chat-files/outgoing/" + peer + "/" + id + ".age").isFile()) continue;
                        File out = new File(context.getFilesDir(), "from-pc");
                        JSONObject request = new JSONObject().put("target", peer).put("id", id)
                            .put("outgoing", true).put("local_only", true).put("document", true);
                        try (ParcelFileDescriptor fd = ParcelFileDescriptor.open(out,
                                ParcelFileDescriptor.MODE_WRITE_ONLY | ParcelFileDescriptor.MODE_CREATE)) {
                            NativeTransfer.chatMediaPreview(request.toString(), fd.getFd());
                        }
                        String text = new String(Files.readAllBytes(out.toPath()), StandardCharsets.UTF_8);
                        if (!"desktop payload".equals(text)) throw new Exception("Wrong file contents on phone");
                        verified = true;
                    }
                    if (!verified) continue;
                    NativeTransfer.chatAction(new JSONObject().put("action","send").put("peer",peer)
                        .put("id","1234567890abcdef1234567890abcdef").put("text","from phone").toString());
                    File received = new File(context.getFilesDir(), "received");
                    for (int j=0; j<200 && !received.exists(); j++) Thread.sleep(200);
                    if (!received.exists()) throw new Exception("Reply did not sync");
                    NativeTransfer.chatLock();
                    assertLocked();
                    result.putString("result","OK");
                    finish(0,result);
                    return;
                }
            }
            throw new Exception("Desktop message or file did not sync");
        } catch(Throwable t) {
            result.putString("failure",android.util.Log.getStackTraceString(t));
            finish(1,result);
        }
    }
    private static void assertLocked() throws Exception {
        try {
            NativeTransfer.chatAction("{\"action\":\"snapshot\"}");
            throw new Exception("Foreground UI kept access after exit");
        } catch (IllegalStateException expected) {
            if (!expected.getMessage().contains("unlock messages first")) throw expected;
        }
    }
}

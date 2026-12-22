package dev.syzweft.signingtest;

import android.Manifest;
import android.content.Intent;
import android.media.AudioManager;
import android.media.AudioDeviceInfo;
import android.widget.Toast;
import android.app.Activity;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MediaActivity extends Activity {
    private static final String HOST = "appassets.androidplatform.net";
    private static final String ORIGIN = "https://" + HOST;
    private static final String PAGE = ORIGIN + "/assets/media.html";
    private static final int PERMISSIONS = 220;
    private static final int MAX_REQUEST = 1_800_000;

    private final ExecutorService worker = Executors.newFixedThreadPool(4);
    static volatile boolean present;
    static volatile boolean closeAfterCall;
    private boolean withCamera;
    private boolean ended;
    private String name;
    private WebView web;
    private AudioManager audio;
    private String options;
    private static final int CAPTURE = 221;
    private PermissionRequest pendingPermission;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON | WindowManager.LayoutParams.FLAG_SECURE);
        audio = getSystemService(AudioManager.class);
        options = getIntent().getStringExtra("options");
        String id = getIntent().getStringExtra("call");
        boolean video;
        try {
            if (id != null) {
                setShowWhenLocked(true);
                setTurnScreenOn(true);
                MessageService.silence(this);
                options = new JSONObject().put("mode","incoming").put("call",id)
                    .put("accept",getIntent().getBooleanExtra("accept",false))
                    .put("video",getIntent().getBooleanExtra("video",false)).toString();
            }
            if (options == null) { finish(); return; }
            JSONObject config = new JSONObject(options);
            video = config.optBoolean("video");
            name = getIntent().getStringExtra("name");
            if (name == null) name = config.optString("label");
            // A locked phone may not display a camera permission dialog.
            // Still answer with audio and receive the remote video.
            if (id != null && video && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED
                    && getSystemService(android.app.KeyguardManager.class).isKeyguardLocked()) {
                config.put("receiveOnlyVideo",true);
                options = config.toString();
                video = false;
            }
            withCamera = video;
            present = true;
        } catch (Exception invalid) { finish(); return; }
        web = new WebView(this);
        web.setBackgroundColor(0xff000000);
        if (getWindow().getInsetsController() != null) {
            int lightFlags = android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                | android.view.WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            getWindow().getInsetsController().setSystemBarsAppearance(0, lightFlags);
        }
        getWindow().setStatusBarColor(0xff000000);
        getWindow().setNavigationBarColor(0xff000000);
        web.setOnApplyWindowInsetsListener((view, insets) -> {
            android.graphics.Insets safe = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom);
            return WindowInsets.CONSUMED;
        });
        web.getSettings().setJavaScriptEnabled(true);
        web.getSettings().setAllowFileAccess(false);
        web.getSettings().setAllowContentAccess(false);
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new Bridge(), "SyzweftMediaBridge");
        web.setWebChromeClient(new WebChromeClient() {
            @Override public void onPermissionRequest(PermissionRequest request) {
                runOnUiThread(() -> askForMedia(request));
            }

            @Override public void onPermissionRequestCanceled(PermissionRequest request) {
                runOnUiThread(() -> {
                    if (pendingPermission == request) pendingPermission = null;
                });
            }
        });

        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !PAGE.equals(request.getUrl().toString());
            }

            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri url = request.getUrl();
                if ("https".equals(url.getScheme()) && HOST.equals(url.getHost()) && url.getPort() == -1) {
                    String path = url.getPath();
                    if ("/assets/Inter.ttf".equals(path)) {
                        try { return new WebResourceResponse("font/ttf", null, getAssets().open("Inter.ttf")); }
                        catch (java.io.IOException e) { return new WebResourceResponse("text/plain", "UTF-8", null); }
                    }
                    String mime = null;
                    if ("/assets/media.html".equals(path)) mime = "text/html";
                    if ("/assets/media.js".equals(path) || "/assets/media-mobile.js".equals(path)) mime = "text/javascript";
                    if ("/assets/media.css".equals(path) || "/assets/tokens.css".equals(path)) mime = "text/css";
                    if (mime != null) {
                        try { return new WebResourceResponse(mime, "UTF-8", getAssets().open(path.substring(8))); }
                        catch (IOException ignored) { /* Reject missing resources. */ }
                    }
                }
                return new WebResourceResponse("text/plain", "UTF-8", 404, "Not Found",
                    java.util.Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
            }

            @Override public void onPageFinished(WebView view, String url) {

                if (PAGE.equals(url) && options != null) {
                    view.evaluateJavascript("window.syzweftOpenMedia(JSON.parse(" + JSONObject.quote(options) + "));", null);
                }
            }
        });
        setContentView(web);
        ArrayList<String> missing = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.RECORD_AUDIO);
        if (video && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) missing.add(Manifest.permission.CAMERA);
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]),CAPTURE);
        else loadCall();
    }

    private void loadCall() {
        try {
            startForegroundService(new Intent(this, ActiveCallService.class)
                .putExtra("camera",withCamera).putExtra("name",name));
        } catch (RuntimeException unavailable) {
            android.util.Log.w("Syzweft","Background call service unavailable");
        }
        audio.setMode(AudioManager.MODE_IN_COMMUNICATION);
        web.loadUrl(PAGE);
    }

    private void askForMedia(PermissionRequest request) {
        Uri origin = request.getOrigin();
        if (!"https".equals(origin.getScheme()) || !HOST.equals(origin.getHost())
                || (origin.getPort() != -1 && origin.getPort() != 443) || pendingPermission != null) {
            request.deny();
            return;
        }
        ArrayList<String> missing = new ArrayList<>();
        for (String resource : request.getResources()) {
            String permission = permissionFor(resource);
            if (permission == null) {
                request.deny();
                return;
            }
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (missing.isEmpty()) request.grant(request.getResources());
        else {
            pendingPermission = request;
            requestPermissions(missing.toArray(new String[0]), PERMISSIONS);
        }
    }

    private String permissionFor(String resource) {
        if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(resource)) return Manifest.permission.RECORD_AUDIO;
        if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(resource)) return Manifest.permission.CAMERA;
        return null;
    }

    @Override public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == CAPTURE) {
            boolean allowed = results.length > 0;
            for (int result:results) allowed &= result == PackageManager.PERMISSION_GRANTED;
            if (allowed) loadCall();
            else {
                Toast.makeText(this,"Allow microphone and camera access in Settings to call.",Toast.LENGTH_LONG).show();
                finish();
            }
            return;
        }
        if (request != PERMISSIONS || pendingPermission == null) return;
        PermissionRequest incoming = pendingPermission;
        pendingPermission = null;
        for (String resource : incoming.getResources()) {
            if (checkSelfPermission(permissionFor(resource)) != PackageManager.PERMISSION_GRANTED) {
                incoming.deny();
                return;
            }
        }
        incoming.grant(incoming.getResources());
    }

    @Override public void onBackPressed() {
        web.evaluateJavascript("window.syzweftCloseMedia();", null);
    }

    private void stopOngoing() {
        if (ended) return;
        ended = true;
        stopService(new Intent(this,ActiveCallService.class));
    }

    @Override protected void onDestroy() {
        present = false;
        stopOngoing();
        if (closeAfterCall) {
            closeAfterCall = false;
            ChatActivity.backgroundAfterExit(getApplicationContext());
        }
        if (pendingPermission != null) pendingPermission.deny();
        pendingPermission = null;
        audio.clearCommunicationDevice();
        audio.setMode(AudioManager.MODE_NORMAL);
        if (getIntent().getBooleanExtra("resumeCall", false)) {
            worker.execute(() -> DeviceSession.endCall(getApplicationContext()));
        }
        worker.shutdown();
        if (web == null) { super.onDestroy(); return; }
        web.removeJavascriptInterface("SyzweftMediaBridge");
        web.destroy();
        super.onDestroy();
    }

    public final class Bridge {
        private final Map<Integer, StringBuilder> requests = new HashMap<>();

        @JavascriptInterface
        public synchronized void requestPart(int id, String part, boolean finished) {
            if (isDestroyed()) return;
            if (!requests.containsKey(id) && requests.size() >= 12) {
                result(id, false, "Too many media requests.");
                return;
            }
            StringBuilder request = requests.computeIfAbsent(id, key -> new StringBuilder());
            if (request.length() + part.length() > MAX_REQUEST) {
                requests.remove(id);
                result(id, false, "Media request is too large.");
                return;
            }
            request.append(part);
            if (!finished) return;
            requests.remove(id);
            String payload = request.toString();
            worker.execute(() -> {
                try {
                    String action = new JSONObject(payload).getString("action");
                    switch (action) {
                        case "call_room": case "call_poll": case "call_send":
                        case "call_relay_start": case "call_relay_stop":

                            result(id, true, NativeTransfer.chatAction(payload));
                            break;
                        default:
                            result(id, false, "Unknown media request.");
                    }
                } catch (Exception error) {
                    result(id, false, error.getMessage() == null ? "Media request failed." : error.getMessage());
                }
            });
        }

        private void result(int id, boolean ok, String content) {
            runOnUiThread(() -> {
                if (isDestroyed()) return;
                int start = 0;
                do {
                    int end = Math.min(content.length(), start + 48000);
                    web.evaluateJavascript("window.syzweftMediaResult(" + id + "," + ok + ","
                        + (end == content.length()) + "," + JSONObject.quote(content.substring(start, end)) + ");", null);
                    start = end;
                } while (start < content.length());
            });
        }

        @JavascriptInterface
        public boolean speaker(boolean enabled) {
            int target = enabled ? AudioDeviceInfo.TYPE_BUILTIN_SPEAKER : AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
            for (AudioDeviceInfo device:audio.getAvailableCommunicationDevices())
                if (device.getType() == target) return audio.setCommunicationDevice(device);
            return false;
        }

        @JavascriptInterface
        public void ended() { runOnUiThread(MediaActivity.this::stopOngoing); }

        @JavascriptInterface
        public void close() { runOnUiThread(MediaActivity.this::finish); }
    }
}

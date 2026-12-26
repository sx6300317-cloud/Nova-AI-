package ai.nova.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.view.View;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.core.content.FileProvider;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    static volatile long lastResume = 0;

    @Override
    protected void onResume() {
        super.onResume();
        lastResume = System.currentTimeMillis();
    }

    private static final String HOST = "appassets.androidx.net";

    private static final int RC_STARTUP = 1;
    private static final int RC_WEB = 2;
    private static final int RC_FILE = 3;
    private static final int RC_IMG = 8;
    private static final int RC_IMGCAM = 9;
    private Uri imgCamUri;
    private static final int RC_CAMERA = 4;
    private static final int RC_APK = 5;
    private static final int RC_PROJ = 6;
    private static final int RC_MODEL = 7;

    static MainActivity current;
    private WebView web;
    private NovaBridge bridge;

    private PermissionRequest pendingWebPermission;
    private ValueCallback<Uri[]> fileCallback;
    private Uri cameraUri;
    private boolean screenFromBubble = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        current = this;
        web = new WebView(this);
        web.setSoundEffectsEnabled(false);       // no "click" when tapping buttons
        web.setHapticFeedbackEnabled(false);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(true);

        bridge = new NovaBridge(this, web);
        web.addJavascriptInterface(bridge, "NovaNative");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {
                Uri u = r.getUrl();
                if (HOST.equals(u.getHost())) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, u));
                } catch (ActivityNotFoundException ignored) { }
                return true; // never let the page navigate away from the app
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(final PermissionRequest req) {
                runOnUiThread(new Runnable() {
                    @Override public void run() { handleWebPermission(req); }
                });
            }

            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                return openFileChooser(cb, p);
            }
        });

        loadApp();
        askStartupPermissions();
        handleIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIntent(intent);
    }

    private String pendingWake = null;

    /** Called by the page once it is ready, so a "Hey Nova" that started the app is never lost. */
    void pageReady() {
        if (pendingWake != null) { String w = pendingWake; pendingWake = null; deliverWake(w); }
    }

    private void deliverWake(String cmd) {
        try {
            web.evaluateJavascript("window.__novaWake&&window.__novaWake(" + org.json.JSONObject.quote(cmd) + ")", null);
        } catch (Exception ignored) { }
    }

    private void handleIntent(Intent i) {
        if (i != null && i.getBooleanExtra("nova_wake", false)) {
            String cmd = i.getStringExtra("nova_wake_cmd");
            i.removeExtra("nova_wake");
            try {
                if (Build.VERSION.SDK_INT >= 27) { setShowWhenLocked(true); setTurnScreenOn(true); }
                else getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED | android.view.WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON);
            } catch (Exception ignored) { }
            if (web != null && web.getProgress() == 100 && bridge != null) deliverWake(cmd == null ? "" : cmd);
            else pendingWake = cmd == null ? "" : cmd;
        }
        if (i != null && i.getBooleanExtra("nova_screen", false)) {
            i.removeExtra("nova_screen");
            screenFromBubble = true;
            requestScreenCapture();
        }
    }

    /** Asks the person to allow screen sharing (Android shows its own confirmation). */
    void requestScreenCapture() {
        try {
            android.media.projection.MediaProjectionManager m =
                    (android.media.projection.MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            startActivityForResult(m.createScreenCaptureIntent(), RC_PROJ);
        } catch (Exception ignored) { }
    }

    /** Reads the bundled page and loads it under a secure https origin (needed for camera/mic). */
    private void loadApp() {
        try {
            InputStream in = getAssets().open("www/index.html");
            ByteArrayOutputStream buf = new ByteArrayOutputStream();
            byte[] chunk = new byte[16384];
            int n;
            while ((n = in.read(chunk)) > 0) buf.write(chunk, 0, n);
            in.close();
            web.loadDataWithBaseURL("https://" + HOST + "/", new String(buf.toByteArray(), StandardCharsets.UTF_8),
                    "text/html", "UTF-8", null);
        } catch (Exception e) {
            web.loadData("<h3>Nova could not start</h3><p>" + e.getClass().getSimpleName() + "</p>", "text/html", "UTF-8");
        }
    }

    // ------------------------------------------------------------------ permissions

    void askStartupPermissions() {
        List<String> need = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.RECORD_AUDIO);
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need.add(Manifest.permission.POST_NOTIFICATIONS);
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), RC_STARTUP);
    }

    private List<String> missingFor(PermissionRequest req) {
        List<String> missing = new ArrayList<>();
        for (String res : req.getResources()) {
            String perm = null;
            if (PermissionRequest.RESOURCE_VIDEO_CAPTURE.equals(res)) perm = Manifest.permission.CAMERA;
            else if (PermissionRequest.RESOURCE_AUDIO_CAPTURE.equals(res)) perm = Manifest.permission.RECORD_AUDIO;
            if (perm != null && checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED
                    && !missing.contains(perm)) missing.add(perm);
        }
        return missing;
    }

    private void handleWebPermission(PermissionRequest req) {
        Uri origin = req.getOrigin();
        if (origin == null || !HOST.equals(origin.getHost())) {
            req.deny();
            return;
        }
        List<String> missing = missingFor(req);
        if (missing.isEmpty()) {
            req.grant(req.getResources());
        } else {
            if (pendingWebPermission != null) pendingWebPermission.deny();
            pendingWebPermission = req;
            requestPermissions(missing.toArray(new String[0]), RC_WEB);
        }
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        if (code == RC_WEB && pendingWebPermission != null) {
            PermissionRequest req = pendingWebPermission;
            pendingWebPermission = null;
            if (missingFor(req).isEmpty()) req.grant(req.getResources());
            else req.deny();
        }
    }

    // ------------------------------------------------------------------ file picker / camera

    private boolean openFileChooser(ValueCallback<Uri[]> cb, WebChromeClient.FileChooserParams p) {
        if (fileCallback != null) fileCallback.onReceiveValue(null);
        fileCallback = cb;

        boolean wantsPhoto = p.isCaptureEnabled() && acceptsImage(p.getAcceptTypes());
        if (wantsPhoto && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            try {
                File dir = new File(getCacheDir(), "captures");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File photo = File.createTempFile("photo_", ".jpg", dir);
                cameraUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", photo);
                Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                cam.putExtra(MediaStore.EXTRA_OUTPUT, cameraUri);
                cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(cam, RC_CAMERA);
                return true;
            } catch (Exception ignored) {
                // fall through to the normal picker
            }
        }
        try {
            startActivityForResult(p.createIntent(), RC_FILE);
        } catch (Exception e) {
            fileCallback = null;
            cb.onReceiveValue(null);
        }
        return true;
    }

    private static boolean acceptsImage(String[] types) {
        if (types == null) return false;
        for (String t : types) if (t != null && t.startsWith("image")) return true;
        return false;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == RC_MODEL) {
            if (resultCode == Activity.RESULT_OK && data != null && data.getData() != null) {
                Uri u = data.getData();
                String name = "model.task";
                try (android.database.Cursor cur = getContentResolver().query(u, null, null, null, null)) {
                    if (cur != null && cur.moveToFirst()) {
                        int ix = cur.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME);
                        if (ix >= 0) name = cur.getString(ix);
                    }
                } catch (Exception ignored) { }
                bridge.offlineImport(u, name);
            }
            return;
        }
        if (requestCode == RC_IMG || requestCode == RC_IMGCAM) {
            List<Uri> uris = new ArrayList<>();
            if (resultCode == Activity.RESULT_OK) {
                if (requestCode == RC_IMGCAM) { if (imgCamUri != null) uris.add(imgCamUri); }
                else if (data != null) {
                    if (data.getClipData() != null) {
                        for (int i = 0; i < data.getClipData().getItemCount(); i++) uris.add(data.getClipData().getItemAt(i).getUri());
                    } else if (data.getData() != null) uris.add(data.getData());
                }
            }
            if (!uris.isEmpty()) bridge.deliverImages(uris);
            return;
        }
        if (requestCode == RC_PROJ) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                LiveService.beginProjection(this, resultCode, data);
                if (screenFromBubble) { screenFromBubble = false; moveTaskToBack(true); } // go back to the app the person was using
            } else {
                screenFromBubble = false;
                bridge.liveEvent("screen_off");
            }
            return;
        }
        if (requestCode == RC_APK) {
            if (resultCode == Activity.RESULT_OK && data != null) {
                List<Uri> uris = new ArrayList<>();
                if (data.getClipData() != null) {
                    for (int i = 0; i < data.getClipData().getItemCount(); i++)
                        uris.add(data.getClipData().getItemAt(i).getUri());
                } else if (data.getData() != null) {
                    uris.add(data.getData());
                }
                if (!uris.isEmpty()) bridge.importApks(uris);
            }
            return;
        }
        if (requestCode != RC_FILE && requestCode != RC_CAMERA) return;
        ValueCallback<Uri[]> cb = fileCallback;
        fileCallback = null;
        if (cb == null) return;
        if (requestCode == RC_CAMERA) {
            cb.onReceiveValue(resultCode == Activity.RESULT_OK && cameraUri != null ? new Uri[]{cameraUri} : null);
        } else {
            cb.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data));
        }
    }

    /** Native photo picker: decodes the picked images here and hands them to the page as base64, so no content:// URI ever reaches the WebView. */
    void pickImages(boolean camera) {
        try {
            if (camera && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
                File dir = new File(getCacheDir(), "captures");
                //noinspection ResultOfMethodCallIgnored
                dir.mkdirs();
                File photo = File.createTempFile("photo_", ".jpg", dir);
                imgCamUri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", photo);
                Intent cam = new Intent(MediaStore.ACTION_IMAGE_CAPTURE);
                cam.putExtra(MediaStore.EXTRA_OUTPUT, imgCamUri);
                cam.addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(cam, RC_IMGCAM);
                return;
            }
            Intent i = new Intent(Intent.ACTION_GET_CONTENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            startActivityForResult(Intent.createChooser(i, "Photos"), RC_IMG);
        } catch (Exception e) {
            bridge.runJsPublic("window.__novaPicked&&window.__novaPicked('[]')");
        }
    }

    // ------------------------------------------------------------------ APK library

    void pickApks() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/vnd.android.package-archive", "application/octet-stream"});
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try {
            startActivityForResult(i, RC_APK);
        } catch (ActivityNotFoundException ignored) { }
    }

    /** @return false if the user first has to allow "install unknown apps" for Nova. */
    boolean installApk(File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName())));
            } catch (ActivityNotFoundException ignored) { }
            return false;
        }
        try {
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", apk);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, "application/vnd.android.package-archive");
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
        } catch (Exception ignored) { }
        return true;
    }

    void pickModel() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        try {
            startActivityForResult(i, RC_MODEL);
        } catch (ActivityNotFoundException ignored) { }
    }

    /** Called from the floating bubble's X: stop the voice chat for sure, and close Nova. */
    void endLiveAndClose() {
        try { if (bridge != null) bridge.stopStt(true); } catch (Exception ignored) { }
        try { web.evaluateJavascript("window.__novaLive&&window.__novaLive('end')", null); } catch (Exception ignored) { }
        web.postDelayed(new Runnable() {
            @Override public void run() { finishAndRemoveTask(); }
        }, 350);
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    protected void onStart() {
        super.onStart();
        LiveService.setVisible(true);
        WakeService.setAppForeground(true);
    }

    @Override
    protected void onStop() {
        super.onStop();
        LiveService.setVisible(false);
        WakeService.setAppForeground(false);
        if (bridge != null) bridge.stopStt(true); // release the microphone when the app is hidden
    }

    @Override
    protected void onDestroy() {
        if (current == this) current = null;
        if (!isChangingConfigurations()) LiveService.stop(this);
        if (bridge != null) bridge.shutdown();
        if (web != null) {
            ((View) web.getParent()).setVisibility(View.GONE);
            web.destroy();
        }
        super.onDestroy();
    }
}

package com.offroadcommand.display;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Insets;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.ValueCallback;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.json.JSONException;
import org.json.JSONObject;

/**
 * One full-screen web page (assets/web) on top of the unit's GPS and storage.
 *
 * The page calls the Bridge methods below through window.Android. This class
 * calls back with window.app.onGps, onMapChanged, onWaypointsChanged,
 * onTripProgress, onTripsChanged, onMedia, onBusy, onMessage and onBack.
 */
public class MainActivity extends Activity {

    private static final String HOST = "offroad.local";
    private static final String PAGE = "https://" + HOST + "/index.html";

    private static final int REQUEST_LOCATION = 1;
    private static final int REQUEST_MAP = 2;
    private static final int REQUEST_IMPORT = 3;
    private static final int REQUEST_EXPORT = 4;

    private final ExecutorService files = Executors.newSingleThreadExecutor();

    private FrameLayout root;
    private WebView web;
    private GpsSource gps;
    private MapFile map;
    private WaypointStore waypoints;
    private TripRecorder trips;
    private MediaSource media;
    private boolean pageReady;
    private boolean started;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        map = new MapFile(new File(getFilesDir(), "active.mbtiles"));
        waypoints = new WaypointStore(new File(getFilesDir(), "waypoints.json"));
        gps = new GpsSource(this, new GpsSource.Listener() {
            @Override
            public void onGps(String json) {
                call("onGps", json);
            }
        });

        trips = TripService.recorder(this);
        media = new MediaSource(this, new MediaSource.Listener() {
            @Override
            public void onMedia(String json) {
                call("onMedia", json);
            }
        });

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        root = new FrameLayout(this);
        setContentView(root);
        createWebView();
        goFullScreen();

        if (!gps.hasPermission()) {
            askForLocation();
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        gps.start();
        media.start();
        trips.setListener(tripListener);
        // Catch up on what was recorded while another app was showing.
        call("onTripsChanged", "");
    }

    @Override
    protected void onResume() {
        super.onResume();
        TripService.start(this);
    }

    @Override
    protected void onStop() {
        started = false;
        gps.stop();
        media.stop();
        trips.setListener(null);
        super.onStop();
    }

    @Override
    protected void onDestroy() {
        files.shutdown();
        root.removeAllViews();
        web.destroy();
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            goFullScreen();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!pageReady) {
            moveTaskToBack(true);
            return;
        }
        web.evaluateJavascript("window.app.onBack()", new ValueCallback<String>() {
            @Override
            public void onReceiveValue(String handled) {
                if (!"true".equals(handled)) {
                    moveTaskToBack(true);
                }
            }
        });
    }

    @Override
    public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(request, permissions, results);
        if (request == REQUEST_LOCATION && started) {
            gps.start();
            TripService.start(this);
        }
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (result != RESULT_OK || data == null || data.getData() == null) {
            return;
        }
        final Uri uri = data.getData();
        final int chosen = request;
        files.execute(new Runnable() {
            @Override
            public void run() {
                if (chosen == REQUEST_MAP) {
                    loadMap(uri);
                } else if (chosen == REQUEST_IMPORT) {
                    importWaypoints(uri);
                } else if (chosen == REQUEST_EXPORT) {
                    exportWaypoints(uri);
                }
            }
        });
    }

    // Called on the service's thread. call() moves to the main one.
    private final TripRecorder.Listener tripListener = new TripRecorder.Listener() {
        @Override
        public void onTripProgress(String json) {
            call("onTripProgress", json);
        }

        @Override
        public void onTripsChanged() {
            call("onTripsChanged", "");
        }

        @Override
        public void onTripError(String text) {
            message(text);
        }
    };

    // ---- Files ----

    private void loadMap(Uri uri) {
        call("onBusy", JSONObject.quote("Copying map..."));
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IOException();
            }
            map.replaceWith(in, new MapFile.Progress() {
                private long shownMb = -1;

                @Override
                public void copied(long bytes) {
                    long mb = bytes >> 20;
                    if (mb >= shownMb + 10) {
                        shownMb = mb;
                        call("onBusy", JSONObject.quote("Copying map... " + mb + " MB"));
                    }
                }
            });
            message("Map loaded.");
            call("onMapChanged", "");
        } catch (MapFile.MapException error) {
            message(error.getMessage());
        } catch (IOException | SecurityException error) {
            message("Could not open that file.");
        } finally {
            call("onBusy", "\"\"");
        }
    }

    private void importWaypoints(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            if (in == null) {
                throw new IOException();
            }
            WaypointStore.ImportResult result =
                    waypoints.importJson(WaypointStore.readText(in));
            String text = "Added " + result.added + " waypoints.";
            if (result.alreadySaved > 0) {
                text += " " + result.alreadySaved + " were already saved.";
            }
            if (result.invalid > 0) {
                text += " " + result.invalid + " were skipped as invalid.";
            }
            message(text);
            call("onWaypointsChanged", "");
        } catch (WaypointStore.StoreException error) {
            message(error.getMessage());
        } catch (IOException | SecurityException error) {
            message("Could not open that file.");
        }
    }

    private void exportWaypoints(Uri uri) {
        try (OutputStream out = getContentResolver().openOutputStream(uri, "wt")) {
            if (out == null) {
                throw new IOException();
            }
            out.write(waypoints.toJson().getBytes(StandardCharsets.UTF_8));
            message("Waypoints exported.");
        } catch (IOException | SecurityException error) {
            message("Could not write that file.");
        }
    }

    private void pickFile(final int request) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                // Some head units ship without Android's own file picker.
                String[] actions = request == REQUEST_EXPORT
                        ? new String[] {Intent.ACTION_CREATE_DOCUMENT}
                        : new String[] {
                                Intent.ACTION_OPEN_DOCUMENT, Intent.ACTION_GET_CONTENT};
                for (String action : actions) {
                    Intent intent = new Intent(action)
                            .addCategory(Intent.CATEGORY_OPENABLE)
                            .setType(request == REQUEST_EXPORT ? "application/json" : "*/*");
                    if (request == REQUEST_EXPORT) {
                        intent.putExtra(Intent.EXTRA_TITLE, "waypoints.json");
                    }
                    try {
                        startActivityForResult(intent, request);
                        return;
                    } catch (ActivityNotFoundException | SecurityException error) {
                        // Try the next one.
                    }
                }
                message("This unit has no file picker the app can use.");
            }
        });
    }

    // ---- Page ----

    /** Methods the page calls as window.Android. They run off the main thread. */
    private final class Bridge {
        @JavascriptInterface
        public void ready() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    pageReady = true;
                    if (started) {
                        gps.stop();
                        gps.start();
                        media.report();
                    }
                }
            });
            if (!waypoints.loadWarning().isEmpty()) {
                message(waypoints.loadWarning());
            }
        }

        @JavascriptInterface
        public String mapInfo() {
            return map.infoJson();
        }

        @JavascriptInterface
        public String waypoints() {
            return waypoints.toJson();
        }

        @JavascriptInterface
        public String createWaypoint(String name, String category, String notes,
                                     double latitude, double longitude) {
            try {
                return reply(waypoints.create(name, category, notes, latitude, longitude), "");
            } catch (WaypointStore.StoreException error) {
                return reply("", error.getMessage());
            }
        }

        @JavascriptInterface
        public String updateWaypoint(String id, String name, String category, String notes) {
            try {
                waypoints.update(id, name, category, notes);
                return reply(id, "");
            } catch (WaypointStore.StoreException error) {
                return reply("", error.getMessage());
            }
        }

        @JavascriptInterface
        public String deleteWaypoint(String id) {
            try {
                waypoints.delete(id);
                return reply(id, "");
            } catch (WaypointStore.StoreException error) {
                return reply("", error.getMessage());
            }
        }

        @JavascriptInterface
        public void pickMap() {
            pickFile(REQUEST_MAP);
        }

        @JavascriptInterface
        public void pickImport() {
            pickFile(REQUEST_IMPORT);
        }

        @JavascriptInterface
        public void pickExport() {
            pickFile(REQUEST_EXPORT);
        }

        @JavascriptInterface
        public void requestLocation() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    askForLocation();
                }
            });
        }

        @JavascriptInterface
        public String trips() {
            return trips.savedJson();
        }

        @JavascriptInterface
        public String currentTrip() {
            return trips.currentJson();
        }

        @JavascriptInterface
        public String tripPoints(String id) {
            return trips.pointsJson(id);
        }

        @JavascriptInterface
        public boolean deleteTrip(String id) {
            return trips.delete(id);
        }

        /** Takes "toggle", "next" or "previous". */
        @JavascriptInterface
        public void mediaCommand(final String name) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    media.command(name);
                }
            });
        }

        /** Moves the volume by this many steps (0 for none) and returns it. */
        @JavascriptInterface
        public String volume(int steps) {
            return media.volume(steps);
        }

        @JavascriptInterface
        public String musicApps() {
            return media.appsJson();
        }

        @JavascriptInterface
        public void openApp(final String name) {
            final Intent intent = getPackageManager().getLaunchIntentForPackage(name);
            if (intent == null) {
                message("That app has no screen to open.");
                return;
            }
            open(intent, "That app could not be opened.");
        }

        @JavascriptInterface
        public String musicCheck() {
            return media.checkJson();
        }

        @JavascriptInterface
        public String screens() {
            return media.screensJson();
        }

        /** Opens one entry of screens(). */
        @JavascriptInterface
        public void openScreen(String screen) {
            ComponentName component = ComponentName.unflattenFromString(screen);
            if (component != null) {
                open(new Intent(Intent.ACTION_MAIN)
                        .addCategory(Intent.CATEGORY_LAUNCHER)
                        .setComponent(component)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        "That app could not be opened. Tap CHANGE to pick another.");
            }
        }

        @JavascriptInterface
        public void openBluetoothSettings() {
            open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS),
                    "This unit has no Android Bluetooth page. Tap CHANGE to pick an app.");
        }

        @JavascriptInterface
        public void openMediaAccess() {
            open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS),
                    "This unit hides that settings page.");
        }

        /** Where Android 13 keeps "Allow restricted settings". */
        @JavascriptInterface
        public void openAppSettings() {
            open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)),
                    "This unit hides that settings page.");
        }

        @JavascriptInterface
        public String systemInfo() {
            return systemJson();
        }
    }

    private void open(final Intent intent, final String problem) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                try {
                    startActivity(intent);
                } catch (ActivityNotFoundException | SecurityException error) {
                    message(problem);
                }
            }
        });
    }

    private static String reply(String id, String error) {
        JSONObject json = new JSONObject();
        try {
            json.put("id", id);
            json.put("error", error);
        } catch (JSONException impossible) {
            return "{}";
        }
        return json.toString();
    }

    @SuppressWarnings("deprecation")
    private String systemJson() {
        DisplayMetrics screen = new DisplayMetrics();
        getWindowManager().getDefaultDisplay().getRealMetrics(screen);
        JSONObject json = new JSONObject();
        try {
            json.put("App", getPackageManager()
                    .getPackageInfo(getPackageName(), 0).versionName);
            json.put("Screen", screen.widthPixels + " x " + screen.heightPixels
                    + ", " + screen.densityDpi + " dpi");
            json.put("Android", Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
            json.put("Unit", Build.MANUFACTURER + " " + Build.MODEL);
            json.put("WebView", WebView.getCurrentWebViewPackage() == null
                    ? "unknown" : WebView.getCurrentWebViewPackage().versionName);
            json.put("GPS hardware", gps.hasGps() ? "yes" : "not found");
            json.put("Free storage",
                    String.format(java.util.Locale.US, "%.1f GB",
                            getFilesDir().getUsableSpace() / 1e9));
        } catch (Exception error) {
            return "{}";
        }
        return json.toString();
    }

    private void askForLocation() {
        requestPermissions(new String[] {
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION}, REQUEST_LOCATION);
    }

    private void message(String text) {
        call("onMessage", JSONObject.quote(text));
    }

    /** Calls window.app.name(argument). The argument must already be JSON. */
    private void call(final String name, final String argument) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (pageReady && !isDestroyed()) {
                    web.evaluateJavascript("window.app." + name + "(" + argument + ")", null);
                }
            }
        });
    }

    private void createWebView() {
        pageReady = false;
        web = new WebView(this);
        web.setBackgroundColor(Color.rgb(11, 17, 23));
        web.setOverScrollMode(View.OVER_SCROLL_NEVER);
        // The page does its own long press. Without this, holding selects text.
        web.setOnLongClickListener(new View.OnLongClickListener() {
            @Override
            public boolean onLongClick(View view) {
                return true;
            }
        });
        web.setHapticFeedbackEnabled(false);

        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setTextZoom(100);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new Client());
        root.addView(web);
        web.loadUrl(PAGE);
    }

    private final class Client extends WebViewClient {
        @Override
        public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !HOST.equals(request.getUrl().getHost());
        }

        @Override
        public WebResourceResponse shouldInterceptRequest(
                WebView view, WebResourceRequest request) {
            Uri url = request.getUrl();
            if (!HOST.equals(url.getHost())) {
                return notFound();
            }
            List<String> path = url.getPathSegments();
            if (path.size() == 4 && "tiles".equals(path.get(0))) {
                return tile(path);
            }
            if (path.size() == 2 && "art".equals(path.get(0))) {
                byte[] art = media.art();
                return art == null ? notFound() : new WebResourceResponse(
                        "image/jpeg", null, new ByteArrayInputStream(art));
            }
            return path.size() == 1 ? asset(path.get(0)) : notFound();
        }

        @Override
        public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            // Android may kill the page's process when memory is short. Start it again.
            root.removeView(view);
            view.destroy();
            createWebView();
            return true;
        }
    }

    private WebResourceResponse tile(List<String> path) {
        byte[] data;
        try {
            data = map.tile(
                    Integer.parseInt(path.get(1)),
                    Integer.parseInt(path.get(2)),
                    Integer.parseInt(path.get(3)));
        } catch (NumberFormatException error) {
            return notFound();
        }
        String type = data == null ? null : MapFile.imageType(data);
        return type == null
                ? notFound()
                : new WebResourceResponse(type, null, new ByteArrayInputStream(data));
    }

    private WebResourceResponse asset(String name) {
        String type = name.endsWith(".html") ? "text/html"
                : name.endsWith(".js") ? "text/javascript"
                : name.endsWith(".css") ? "text/css"
                : "application/octet-stream";
        try {
            return new WebResourceResponse(type, "utf-8", getAssets().open("web/" + name));
        } catch (IOException error) {
            return notFound();
        }
    }

    private static WebResourceResponse notFound() {
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not Found",
                Collections.<String, String>emptyMap(),
                new ByteArrayInputStream(new byte[0]));
    }

    // ---- Window ----

    @SuppressWarnings("deprecation")
    private void goFullScreen() {
        if (Build.VERSION.SDK_INT >= 30) {
            getWindow().setDecorFitsSystemWindows(false);
            WindowInsetsController bars = getWindow().getInsetsController();
            if (bars != null) {
                bars.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                bars.hide(WindowInsets.Type.systemBars());
            }
            // Keep the page above the keyboard, and clear of bars the unit won't hide.
            root.setOnApplyWindowInsetsListener(new View.OnApplyWindowInsetsListener() {
                @Override
                public WindowInsets onApplyWindowInsets(View view, WindowInsets insets) {
                    Insets used = insets.getInsets(
                            WindowInsets.Type.systemBars() | WindowInsets.Type.ime());
                    view.setPadding(used.left, used.top, used.right, used.bottom);
                    return WindowInsets.CONSUMED;
                }
            });
        } else {
            root.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
        }
    }
}

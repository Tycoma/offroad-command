package com.offroadcommand.display;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.provider.Settings;
import android.view.KeyEvent;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Shows and controls whatever music app is playing on the unit.
 *
 * Song details need notification access. Without it, the buttons still work by
 * sending the same key presses a steering wheel button would.
 * Use from the main thread, except where noted.
 */
final class MediaSource {

    interface Listener {
        void onMedia(String json);
    }

    private static final int ART_PIXELS = 480;
    private static final Pattern PHONE_NAME = Pattern.compile(
            "bluetooth|\\bbt|btmusic|btphone|carplay|android ?auto|[zt]link|phone ?link|easyconn",
            Pattern.CASE_INSENSITIVE);

    private final Context context;
    private final MediaSessionManager manager;
    private final AudioManager audio;
    private final ComponentName component;
    private final Listener listener;

    private final List<MediaController> controllers = new ArrayList<>();
    private MediaController current;
    private boolean running;

    private Bitmap artSource;
    private volatile byte[] art;
    private int artVersion;

    MediaSource(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        manager = (MediaSessionManager) context.getSystemService(Context.MEDIA_SESSION_SERVICE);
        audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        component = new ComponentName(context, MediaListener.class);
    }

    boolean hasAccess() {
        String allowed = Settings.Secure.getString(
                context.getContentResolver(), "enabled_notification_listeners");
        if (allowed != null) {
            for (String name : allowed.split(":")) {
                if (component.equals(ComponentName.unflattenFromString(name))) {
                    return true;
                }
            }
        }
        return false;
    }

    void start() {
        if (!running && hasAccess()) {
            try {
                manager.addOnActiveSessionsChangedListener(sessionsListener, component);
                running = true;
                follow(manager.getActiveSessions(component));
                return;
            } catch (SecurityException error) {
                stop();
            }
        }
        report();
    }

    void stop() {
        manager.removeOnActiveSessionsChangedListener(sessionsListener);
        running = false;
        follow(null);
    }

    private void follow(List<MediaController> sessions) {
        for (MediaController controller : controllers) {
            controller.unregisterCallback(callback);
        }
        controllers.clear();
        if (sessions != null) {
            for (MediaController controller : sessions) {
                controllers.add(controller);
                controller.registerCallback(callback);
            }
        }
        choose();
    }

    /** Follows the app that is playing, or else stays with the last one that was. */
    private void choose() {
        MediaController next = null;
        for (MediaController controller : controllers) {
            if (isPlaying(controller)) {
                next = controller;
                break;
            }
            if (current != null
                    && controller.getSessionToken().equals(current.getSessionToken())) {
                next = controller;
            }
        }
        if (next == null && !controllers.isEmpty()) {
            next = controllers.get(0);
        }
        current = next;
        if (running) {
            report();
        }
    }

    private static boolean isPlaying(MediaController controller) {
        PlaybackState state = controller.getPlaybackState();
        if (state == null) {
            return false;
        }
        switch (state.getState()) {
            case PlaybackState.STATE_PLAYING:
            case PlaybackState.STATE_BUFFERING:
            case PlaybackState.STATE_FAST_FORWARDING:
            case PlaybackState.STATE_REWINDING:
            case PlaybackState.STATE_SKIPPING_TO_NEXT:
            case PlaybackState.STATE_SKIPPING_TO_PREVIOUS:
                return true;
            default:
                return false;
        }
    }

    void report() {
        JSONObject json = new JSONObject();
        try {
            json.put("access", hasAccess());
            json.put("playing", current == null ? audio.isMusicActive() : isPlaying(current));
            json.put("app", current == null ? "" : appName(current.getPackageName()));
            json.put("package", current == null ? "" : current.getPackageName());
            MediaMetadata song = current == null ? null : current.getMetadata();
            json.put("title", first(song,
                    MediaMetadata.METADATA_KEY_TITLE,
                    MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
            json.put("artist", first(song,
                    MediaMetadata.METADATA_KEY_ARTIST,
                    MediaMetadata.METADATA_KEY_ALBUM_ARTIST,
                    MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE));
            json.put("album", first(song, MediaMetadata.METADATA_KEY_ALBUM));
            updateArt(song);
            json.put("art", art == null ? 0 : artVersion);
        } catch (JSONException error) {
            return;
        }
        listener.onMedia(json.toString());
    }

    private static String first(MediaMetadata song, String... keys) {
        if (song != null) {
            for (String key : keys) {
                CharSequence text = song.getText(key);
                if (text != null && text.toString().trim().length() > 0) {
                    return text.toString().trim();
                }
            }
        }
        return "";
    }

    private void updateArt(MediaMetadata song) {
        Bitmap bitmap = null;
        if (song != null) {
            bitmap = song.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (bitmap == null) {
                bitmap = song.getBitmap(MediaMetadata.METADATA_KEY_ART);
            }
            if (bitmap == null) {
                bitmap = song.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            }
        }
        // getMetadata() hands out a new copy each time, so compare the pixels.
        if (bitmap == null ? artSource == null
                : artSource != null && bitmap.sameAs(artSource)) {
            return;
        }
        artSource = bitmap;
        artVersion++;
        if (bitmap == null) {
            art = null;
            return;
        }
        float scale = Math.min(1f,
                (float) ART_PIXELS / Math.max(bitmap.getWidth(), bitmap.getHeight()));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Bitmap.createScaledBitmap(bitmap,
                Math.max(1, Math.round(bitmap.getWidth() * scale)),
                Math.max(1, Math.round(bitmap.getHeight() * scale)), true)
                .compress(Bitmap.CompressFormat.JPEG, 85, out);
        art = out.toByteArray();
    }

    /** The current cover as a JPEG, or null. Safe on any thread. */
    byte[] art() {
        return art;
    }

    // ---- Controls ----

    void command(String name) {
        if (current == null) {
            int key = "next".equals(name) ? KeyEvent.KEYCODE_MEDIA_NEXT
                    : "previous".equals(name) ? KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    : KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            long now = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, key, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, key, 0));
            return;
        }
        MediaController.TransportControls controls = current.getTransportControls();
        if ("next".equals(name)) {
            controls.skipToNext();
        } else if ("previous".equals(name)) {
            controls.skipToPrevious();
        } else if (isPlaying(current)) {
            controls.pause();
        } else {
            controls.play();
        }
    }

    /** Moves the volume by this many steps and returns it, with whether sound is playing. Safe on any thread. */
    String volume(int steps) {
        JSONObject json = new JSONObject();
        try {
            if (steps != 0) {
                audio.adjustStreamVolume(AudioManager.STREAM_MUSIC,
                        steps > 0 ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER, 0);
            }
            json.put("level", audio.getStreamVolume(AudioManager.STREAM_MUSIC));
            json.put("max", audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            json.put("fixed", audio.isVolumeFixed());
            json.put("sound", audio.isMusicActive());
        } catch (JSONException | SecurityException error) {
            return "{\"level\":0,\"max\":0,\"fixed\":true}";
        }
        return json.toString();
    }

    // ---- Music check ----

    /** What the unit shares about music, as [[name, value], ...]. Safe on any thread. */
    String checkJson() {
        JSONArray facts = new JSONArray();
        boolean access = hasAccess();
        fact(facts, "Song info", access ? "allowed" : "NOT ALLOWED");
        if (access) {
            try {
                List<MediaController> sessions = manager.getActiveSessions(component);
                if (sessions.isEmpty()) {
                    fact(facts, "Apps sharing music", "none");
                }
                for (MediaController session : sessions) {
                    String name = session.getPackageName();
                    fact(facts, appName(name), name + "\n" + describe(session));
                }
            } catch (SecurityException error) {
                fact(facts, "Apps sharing music", "blocked by the unit");
            }
        }
        fact(facts, "Sound playing", audio.isMusicActive() ? "yes" : "no");
        StringBuilder sounds = new StringBuilder();
        for (AudioPlaybackConfiguration sound : audio.getActivePlaybackConfigurations()) {
            String kind = usageName(sound.getAudioAttributes().getUsage());
            sounds.append(sounds.length() == 0 ? "" : ", ").append(kind);
        }
        fact(facts, "Sounds seen", sounds.length() == 0 ? "none" : sounds.toString());
        try {
            JSONArray screens = new JSONArray(screensJson());
            for (int i = 0; i < screens.length(); i++) {
                JSONObject screen = screens.getJSONObject(i);
                if (screen.getBoolean("phone")) {
                    fact(facts, "Phone app", screen.getString("name") + "\n"
                            + screen.getString("screen"));
                }
            }
        } catch (JSONException impossible) {
            // Leave the phone apps out.
        }
        return facts.toString();
    }

    private static String describe(MediaController session) {
        PlaybackState state = session.getPlaybackState();
        MediaMetadata song = session.getMetadata();
        String title = first(song, MediaMetadata.METADATA_KEY_TITLE,
                MediaMetadata.METADATA_KEY_DISPLAY_TITLE);
        long actions = state == null ? 0 : state.getActions();
        return (state == null ? "no play state" : isPlaying(session) ? "playing" : "not playing")
                + ", " + (title.isEmpty() ? "no song name" : "\"" + title + "\"")
                + ", " + ((actions & PlaybackState.ACTION_SKIP_TO_NEXT) != 0
                        ? "can skip" : "no skip");
    }

    private static void fact(JSONArray facts, String name, String value) {
        facts.put(new JSONArray().put(name).put(value));
    }

    private static String usageName(int usage) {
        switch (usage) {
            case AudioAttributes.USAGE_MEDIA:
                return "music";
            case AudioAttributes.USAGE_VOICE_COMMUNICATION:
                return "call";
            case AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE:
                return "directions";
            default:
                return "type " + usage;
        }
    }

    // ---- Music apps ----

    /** Installed apps that play music, as [{"package", "name"}]. Safe on any thread. */
    String appsJson() {
        PackageManager packages = context.getPackageManager();
        List<ResolveInfo> found = new ArrayList<>(packages.queryIntentServices(
                new Intent("android.media.browse.MediaBrowserService"), 0));
        Map<String, String> names = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        for (ResolveInfo info : found) {
            add(names, packages, info.serviceInfo.packageName);
        }
        for (ResolveInfo info : packages.queryIntentActivities(
                new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_APP_MUSIC), 0)) {
            add(names, packages, info.activityInfo.packageName);
        }
        JSONArray list = new JSONArray();
        try {
            for (Map.Entry<String, String> entry : names.entrySet()) {
                list.put(new JSONObject()
                        .put("name", entry.getKey())
                        .put("package", entry.getValue()));
            }
        } catch (JSONException impossible) {
            return "[]";
        }
        return list.toString();
    }

    /**
     * Everything on the home screen, as [{"name", "screen", "phone"}]. phone marks
     * names that look like Bluetooth or phone mirroring. Safe on any thread.
     *
     * Head units often pack several screens (radio, Bluetooth) into one package,
     * so each entry names its own screen rather than its package.
     */
    String screensJson() {
        PackageManager packages = context.getPackageManager();
        Map<String, JSONObject> screens = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        try {
            for (ResolveInfo info : packages.queryIntentActivities(
                    new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)) {
                String owner = info.activityInfo.packageName;
                if (owner.equals(context.getPackageName())) {
                    continue;
                }
                String name = info.loadLabel(packages).toString();
                String screen = new ComponentName(
                        owner, info.activityInfo.name).flattenToString();
                screens.put(name + " " + screen, new JSONObject()
                        .put("name", name)
                        .put("screen", screen)
                        .put("phone", PHONE_NAME.matcher(name + " " + screen).find()));
            }
        } catch (JSONException impossible) {
            return "[]";
        }
        return new JSONArray(screens.values()).toString();
    }

    private void add(Map<String, String> names, PackageManager packages, String name) {
        if (packages.getLaunchIntentForPackage(name) != null) {
            names.put(appName(name), name);
        }
    }

    private String appName(String name) {
        PackageManager packages = context.getPackageManager();
        try {
            return packages.getApplicationLabel(
                    packages.getApplicationInfo(name, 0)).toString();
        } catch (PackageManager.NameNotFoundException error) {
            return "";
        }
    }

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> sessions) {
                    follow(sessions);
                }
            };

    private final MediaController.Callback callback = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            choose();
        }

        @Override
        public void onMetadataChanged(MediaMetadata metadata) {
            report();
        }
    };
}

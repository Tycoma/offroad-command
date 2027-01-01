package com.offroadcommand.display;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Saved waypoints, kept in one JSON file.
 *
 * The file has the same format as data/waypoints.json on the Raspberry Pi
 * (backend/waypoint_manager.py), so files move between the two unchanged.
 */
final class WaypointStore {

    static final class StoreException extends Exception {
        StoreException(String message) {
            super(message);
        }
    }

    static final class ImportResult {
        int added;
        int alreadySaved;
        int invalid;
    }

    private final File file;
    private JSONArray waypoints;
    private String loadWarning = "";

    WaypointStore(File file) {
        this.file = file;
        load();
    }

    /** Empty unless the saved file was unreadable at startup. */
    synchronized String loadWarning() {
        return loadWarning;
    }

    synchronized String toJson() {
        return waypoints.toString();
    }

    synchronized String create(String name, String category, String notes,
                               double latitude, double longitude) throws StoreException {
        String cleanName = name.trim();
        if (cleanName.isEmpty()) {
            throw new StoreException("Enter a waypoint name.");
        }
        if (!validCoordinates(latitude, longitude)) {
            throw new StoreException("Those coordinates are not valid.");
        }
        String id = UUID.randomUUID().toString();
        try {
            JSONObject waypoint = new JSONObject();
            waypoint.put("id", id);
            waypoint.put("name", cleanName);
            waypoint.put("latitude", latitude);
            waypoint.put("longitude", longitude);
            waypoint.put("category", cleanCategory(category));
            waypoint.put("icon", "pin");
            waypoint.put("color", "#ffb347");
            waypoint.put("notes", notes.trim());
            waypoint.put("created", utcNow());

            JSONArray next = copy();
            next.put(waypoint);
            save(next);
        } catch (JSONException error) {
            throw new StoreException("Could not save the waypoint.");
        }
        return id;
    }

    synchronized void update(String id, String name, String category, String notes)
            throws StoreException {
        String cleanName = name.trim();
        if (cleanName.isEmpty()) {
            throw new StoreException("Enter a waypoint name.");
        }
        try {
            JSONArray next = copy();
            JSONObject waypoint = find(next, id);
            if (waypoint == null) {
                throw new StoreException("That waypoint no longer exists.");
            }
            waypoint.put("name", cleanName);
            waypoint.put("category", cleanCategory(category));
            waypoint.put("notes", notes.trim());
            save(next);
        } catch (JSONException error) {
            throw new StoreException("Could not save the waypoint.");
        }
    }

    synchronized void delete(String id) throws StoreException {
        JSONArray next = new JSONArray();
        for (int i = 0; i < waypoints.length(); i++) {
            JSONObject waypoint = waypoints.optJSONObject(i);
            if (waypoint != null && !id.equals(waypoint.optString("id"))) {
                next.put(waypoint);
            }
        }
        save(next);
    }

    /** Adds waypoints from a waypoints.json file. Saved ones are never changed. */
    synchronized ImportResult importJson(String text) throws StoreException {
        ImportResult result = new ImportResult();
        try {
            JSONArray incoming = new JSONArray(text);
            JSONArray next = copy();
            for (int i = 0; i < incoming.length(); i++) {
                JSONObject source = incoming.optJSONObject(i);
                if (source == null
                        || source.optString("name").trim().isEmpty()
                        || !validCoordinates(
                                source.optDouble("latitude"),
                                source.optDouble("longitude"))) {
                    result.invalid++;
                    continue;
                }
                String id = source.optString("id");
                if (id.isEmpty()) {
                    source.put("id", UUID.randomUUID().toString());
                } else if (find(next, id) != null) {
                    result.alreadySaved++;
                    continue;
                }
                next.put(source);
                result.added++;
            }
            if (result.added > 0) {
                save(next);
            }
        } catch (JSONException error) {
            throw new StoreException("That is not a waypoints.json file.");
        }
        return result;
    }

    private void load() {
        waypoints = new JSONArray();
        if (!file.exists()) {
            return;
        }
        try (InputStream in = new FileInputStream(file)) {
            waypoints = new JSONArray(readText(in));
        } catch (IOException | JSONException error) {
            // Keep the unreadable file. The next save would replace it.
            File kept = new File(file.getPath() + ".unreadable-" + System.currentTimeMillis());
            boolean moved = file.renameTo(kept);
            loadWarning = "Saved waypoints could not be read."
                    + (moved ? " The old file was kept as " + kept.getName() + "." : "");
        }
    }

    private void save(JSONArray next) throws StoreException {
        File temporary = new File(file.getPath() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(temporary)) {
            out.write(next.toString().getBytes(StandardCharsets.UTF_8));
            // The unit loses power with the key, so flush before replacing.
            out.getFD().sync();
        } catch (IOException error) {
            throw new StoreException("Could not save waypoints. Is storage full?");
        }
        if (!temporary.renameTo(file)) {
            throw new StoreException("Could not save waypoints.");
        }
        waypoints = next;
    }

    private JSONArray copy() throws JSONException {
        return new JSONArray(waypoints.toString());
    }

    private static JSONObject find(JSONArray list, String id) {
        for (int i = 0; i < list.length(); i++) {
            JSONObject waypoint = list.optJSONObject(i);
            if (waypoint != null && id.equals(waypoint.optString("id"))) {
                return waypoint;
            }
        }
        return null;
    }

    private static boolean validCoordinates(double latitude, double longitude) {
        // NaN fails both comparisons.
        return Math.abs(latitude) <= 90 && Math.abs(longitude) <= 180;
    }

    private static String cleanCategory(String category) {
        String clean = category.trim();
        return clean.isEmpty() ? "Waypoint" : clean;
    }

    private static String utcNow() {
        SimpleDateFormat format =
                new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'+00:00'", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("UTC"));
        return format.format(new Date());
    }

    static String readText(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[16384];
        int count;
        while ((count = in.read(buffer)) > 0) {
            out.write(buffer, 0, count);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }
}

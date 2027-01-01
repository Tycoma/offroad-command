package com.offroadcommand.display;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Records a trip by itself whenever the car moves, and saves it once the car
 * has stood still for five minutes. Same rules as backend/track_manager.py.
 *
 * Each saved trip is one file with two lines: a summary, then the points. The
 * list of trips reads only the first line, so long trips don't slow it down.
 * The trip under way is a text file that gains one line per point, so a power
 * cut loses at most a few seconds.
 */
final class TripRecorder {

    interface Listener {
        /** A point was added, or recording started or stopped. */
        void onTripProgress(String json);

        void onTripsChanged();

        void onTripError(String message);
    }

    static final double START_MPS = 3.0 / 2.23694;
    static final double MIN_POINT_METERS = 8;
    /** Shorter trips are GPS drift or moving the car around the garage. */
    static final double MIN_TRIP_METERS = 100;
    static final long STOP_MS = 5 * 60 * 1000;
    private static final long FLUSH_MS = 10 * 1000;

    private final File directory;
    private final File currentFile;
    private final List<JSONObject> saved = new ArrayList<>();
    private Listener listener;

    // The trip under way.
    private boolean recording;
    private final List<double[]> points = new ArrayList<>();
    private double meters;
    private double topSpeed;
    private long startedAt;
    private long movedAt;
    private long movedClock;
    private FileOutputStream out;
    private long flushedClock;

    /**
     * @param now   the time of day, in milliseconds
     * @param clock milliseconds that only ever count up, as do all "clock" values here
     */
    TripRecorder(File directory, long now, long clock) {
        this.directory = directory;
        currentFile = new File(directory, "current.txt");
        directory.mkdirs();
        loadSaved();
        recover(now, clock);
    }

    synchronized void setListener(Listener listener) {
        this.listener = listener;
    }

    // ---- Recording ----

    /** Takes each GPS position. time is the GPS time, in milliseconds. */
    synchronized void onFix(long time, double latitude, double longitude,
                            double speed, long clock) {
        if (recording && time - movedAt >= STOP_MS) {
            finish(false);
        }
        boolean moving = speed >= START_MPS;
        if (!recording) {
            if (!moving) {
                return;
            }
            start(time);
        }
        if (moving) {
            movedAt = time;
            movedClock = clock;
            topSpeed = Math.max(topSpeed, speed);
        }
        double step = 0;
        if (!points.isEmpty()) {
            double[] last = points.get(points.size() - 1);
            step = distance(last[0], last[1], latitude, longitude);
            if (step < MIN_POINT_METERS) {
                return;
            }
        }
        meters += step;
        points.add(new double[] {latitude, longitude});
        writePoint(time, latitude, longitude, speed, clock);
        report(latitude, longitude);
    }

    /** Ends the trip even when GPS has gone quiet. Call now and then. */
    synchronized void onTick(long clock) {
        if (recording && clock - movedClock >= STOP_MS) {
            finish(false);
        }
    }

    private void start(long time) {
        clearCurrent();
        recording = true;
        startedAt = time;
        try {
            out = new FileOutputStream(currentFile);
        } catch (IOException error) {
            fail("Could not save this trip. Is storage full?");
        }
    }

    private void writePoint(long time, double latitude, double longitude,
                            double speed, long clock) {
        if (out == null) {
            return;
        }
        try {
            String line = time + "," + latitude + "," + longitude + "," + speed + "\n";
            out.write(line.getBytes(StandardCharsets.UTF_8));
            // The unit can lose power with the key.
            if (clock - flushedClock >= FLUSH_MS) {
                out.getFD().sync();
                flushedClock = clock;
            }
        } catch (IOException error) {
            closeCurrent();
            fail("Could not save this trip. Is storage full?");
        }
    }

    /** Saves the trip under way. Its end is the last time the car moved. */
    private void finish(boolean recovered) {
        closeCurrent();
        boolean keep = points.size() >= 2 && meters >= MIN_TRIP_METERS;
        if (keep) {
            try {
                JSONObject summary = new JSONObject();
                summary.put("id", UUID.randomUUID().toString());
                summary.put("name", "Trip " + format("yyyy-MM-dd HH:mm", startedAt, null));
                summary.put("distanceMeters", meters);
                summary.put("durationSeconds", Math.max(0, movedAt - startedAt) / 1000.0);
                summary.put("topSpeedMps", topSpeed);
                summary.put("started", utc(startedAt));
                summary.put("ended", utc(movedAt));
                summary.put("recovered", recovered);
                writeTrip(summary);
                saved.add(0, summary);
            } catch (IOException | JSONException error) {
                // current.txt stays until the next trip, so reopening the app tries again.
                clearCurrent();
                fail("Could not save the trip. Is storage full?");
                report(0, 0);
                return;
            }
        }
        currentFile.delete();
        clearCurrent();
        report(0, 0);
        if (keep && listener != null) {
            listener.onTripsChanged();
        }
    }

    private void clearCurrent() {
        closeCurrent();
        recording = false;
        points.clear();
        meters = 0;
        topSpeed = 0;
        startedAt = movedAt = movedClock = flushedClock = 0;
    }

    private void closeCurrent() {
        if (out != null) {
            try {
                out.close();
            } catch (IOException ignored) {
                // Nothing more to write.
            }
            out = null;
        }
    }

    /**
     * Picks up a trip that was under way when the app or the unit stopped. A stop
     * shorter than the usual five minutes carries on as the same trip.
     */
    private void recover(long now, long clock) {
        if (!currentFile.exists()) {
            return;
        }
        try (BufferedReader in = reader(currentFile)) {
            String line;
            while ((line = in.readLine()) != null) {
                recoverPoint(line);
            }
        } catch (IOException error) {
            // Keep the points read so far.
        }
        if (points.isEmpty()) {
            currentFile.delete();
            clearCurrent();
            return;
        }
        recording = true;
        long idle = now - movedAt;
        if (idle < 0 || idle >= STOP_MS) {
            finish(true);
            return;
        }
        movedClock = clock - idle;
        try {
            out = new FileOutputStream(currentFile, true);
            // Close off a line that the power cut may have left half written.
            out.write('\n');
        } catch (IOException error) {
            closeCurrent();
        }
    }

    private void recoverPoint(String line) {
        String[] parts = line.split(",");
        if (parts.length != 4) {
            return;
        }
        try {
            long time = Long.parseLong(parts[0]);
            double latitude = Double.parseDouble(parts[1]);
            double longitude = Double.parseDouble(parts[2]);
            double speed = Double.parseDouble(parts[3]);
            if (points.isEmpty()) {
                startedAt = movedAt = time;
            } else {
                double[] last = points.get(points.size() - 1);
                meters += distance(last[0], last[1], latitude, longitude);
            }
            points.add(new double[] {latitude, longitude});
            if (speed >= START_MPS) {
                movedAt = time;
                topSpeed = Math.max(topSpeed, speed);
            }
        } catch (NumberFormatException error) {
            // A damaged line. Skip it.
        }
    }

    // ---- Saved trips ----

    private void loadSaved() {
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        // Names start with the trip's start time, so this is oldest first.
        Arrays.sort(files);
        for (File file : files) {
            if (!file.getName().endsWith(".trip")) {
                continue;
            }
            try (BufferedReader in = reader(file)) {
                JSONObject summary = new JSONObject(String.valueOf(in.readLine()));
                if (!summary.optString("id").isEmpty()) {
                    saved.add(summary);
                }
            } catch (IOException | JSONException error) {
                // Leave a damaged file where it is, out of the list.
            }
        }
        Collections.reverse(saved);
    }

    private void writeTrip(JSONObject summary) throws IOException, JSONException {
        StringBuilder text = new StringBuilder(summary.toString()).append('\n');
        appendPoints(text);
        String name = format("yyyyMMdd-HHmmss", startedAt, "UTC")
                + "-" + summary.getString("id");
        File temporary = new File(directory, name + ".tmp");
        try (FileOutputStream file = new FileOutputStream(temporary)) {
            file.write(text.toString().getBytes(StandardCharsets.UTF_8));
            file.getFD().sync();
        }
        if (!temporary.renameTo(new File(directory, name + ".trip"))) {
            throw new IOException();
        }
    }

    private File fileOf(String id) {
        File[] files = directory.listFiles();
        if (files != null && !id.isEmpty()) {
            for (File file : files) {
                if (file.getName().endsWith("-" + id + ".trip")) {
                    return file;
                }
            }
        }
        return null;
    }

    synchronized String savedJson() {
        return new JSONArray(saved).toString();
    }

    /** A saved trip's path as [[latitude, longitude], ...]. */
    synchronized String pointsJson(String id) {
        File file = fileOf(id);
        if (file != null) {
            try (BufferedReader in = reader(file)) {
                in.readLine();
                return new JSONArray(String.valueOf(in.readLine())).toString();
            } catch (IOException | JSONException error) {
                // Fall through.
            }
        }
        return "[]";
    }

    synchronized boolean delete(String id) {
        File file = fileOf(id);
        if (file != null && !file.delete()) {
            return false;
        }
        for (int i = saved.size() - 1; i >= 0; i--) {
            if (id.equals(saved.get(i).optString("id"))) {
                saved.remove(i);
            }
        }
        return true;
    }

    /** The trip under way, with its whole path. */
    synchronized String currentJson() {
        StringBuilder text = new StringBuilder();
        appendPoints(text);
        String status = statusJson(null);
        return status.substring(0, status.length() - 1) + ",\"points\":" + text + "}";
    }

    // ---- Helpers ----

    private void report(double latitude, double longitude) {
        if (listener != null) {
            listener.onTripProgress(statusJson(
                    recording ? new double[] {latitude, longitude} : null));
        }
    }

    private void fail(String message) {
        if (listener != null) {
            listener.onTripError(message);
        }
    }

    private String statusJson(double[] point) {
        try {
            JSONObject json = new JSONObject();
            json.put("recording", recording);
            json.put("startedAt", startedAt);
            json.put("distanceMeters", meters);
            json.put("topSpeedMps", topSpeed);
            if (point != null) {
                json.put("point", new JSONArray().put(point[0]).put(point[1]));
            }
            return json.toString();
        } catch (JSONException impossible) {
            return "{\"recording\":false}";
        }
    }

    private void appendPoints(StringBuilder text) {
        text.append('[');
        for (int i = 0; i < points.size(); i++) {
            double[] point = points.get(i);
            text.append(i == 0 ? "[" : ",[")
                    .append(point[0]).append(',').append(point[1]).append(']');
        }
        text.append(']');
    }

    private static BufferedReader reader(File file) throws IOException {
        return new BufferedReader(new InputStreamReader(
                new FileInputStream(file), StandardCharsets.UTF_8));
    }

    private static String utc(long time) {
        return format("yyyy-MM-dd'T'HH:mm:ss.SSS'+00:00'", time, "UTC");
    }

    private static String format(String pattern, long time, String zone) {
        SimpleDateFormat format = new SimpleDateFormat(pattern, Locale.US);
        if (zone != null) {
            format.setTimeZone(TimeZone.getTimeZone(zone));
        }
        return format.format(new Date(time));
    }

    static double distance(double lat1, double lon1, double lat2, double lon2) {
        double a = Math.pow(Math.sin(Math.toRadians(lat2 - lat1) / 2), 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.pow(Math.sin(Math.toRadians(lon2 - lon1) / 2), 2);
        return 6371000 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }
}

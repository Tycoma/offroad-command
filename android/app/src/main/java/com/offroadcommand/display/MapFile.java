package com.offroadcommand.display;

import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

import org.json.JSONException;
import org.json.JSONObject;

/** The offline map: one raster MBTiles file in the app's own storage. */
final class MapFile {

    interface Progress {
        void copied(long bytes);
    }

    static final class MapException extends Exception {
        MapException(String message) {
            super(message);
        }
    }

    private final File file;
    private SQLiteDatabase database;
    private long version;

    MapFile(File file) {
        this.file = file;
        openIfPresent();
    }

    /** Copies a chosen file in, checks it, and only then replaces the current map. */
    void replaceWith(InputStream in, Progress progress) throws MapException {
        File temporary = new File(file.getPath() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(temporary)) {
                byte[] buffer = new byte[1 << 20];
                long total = 0;
                int count;
                while ((count = in.read(buffer)) > 0) {
                    out.write(buffer, 0, count);
                    total += count;
                    progress.copied(total);
                }
                out.getFD().sync();
            } catch (IOException error) {
                throw new MapException(
                        "Could not copy the map. Check the USB stick and free storage.");
            }
            check(temporary);
            synchronized (this) {
                close();
                boolean moved = temporary.renameTo(file);
                openIfPresent();
                if (!moved) {
                    throw new MapException("Could not save the map.");
                }
            }
        } finally {
            temporary.delete();
        }
    }

    /** Map details for the page, or an empty object when no map is loaded. */
    synchronized String infoJson() {
        JSONObject info = new JSONObject();
        if (database == null) {
            return info.toString();
        }
        try {
            info.put("version", version);
            info.put("sizeBytes", file.length());
            info.put("name", metadata("name"));
            info.put("attribution", metadata("attribution"));
            info.put("bounds", metadata("bounds"));
            try {
                info.put("minZoom", Integer.parseInt(metadata("minzoom").trim()));
                info.put("maxZoom", Integer.parseInt(metadata("maxzoom").trim()));
            } catch (NumberFormatException notListed) {
                // Slower on a large map, so only when the file does not say.
                try (Cursor cursor = database.rawQuery(
                        "SELECT MIN(zoom_level), MAX(zoom_level) FROM tiles", null)) {
                    cursor.moveToFirst();
                    info.put("minZoom", cursor.getInt(0));
                    info.put("maxZoom", cursor.getInt(1));
                }
            }
        } catch (JSONException | SQLiteException error) {
            return "{}";
        }
        return info.toString();
    }

    /** One tile by Leaflet (XYZ) address, or null when the map does not have it. */
    synchronized byte[] tile(int zoom, int column, int row) {
        if (database == null || zoom < 0 || zoom > 30) {
            return null;
        }
        // MBTiles counts rows from the south, Leaflet from the north.
        int tmsRow = (1 << zoom) - 1 - row;
        try (Cursor cursor = database.rawQuery(
                "SELECT tile_data FROM tiles"
                        + " WHERE zoom_level = ? AND tile_column = ? AND tile_row = ?",
                new String[] {
                        String.valueOf(zoom), String.valueOf(column), String.valueOf(tmsRow)})) {
            return cursor.moveToFirst() ? cursor.getBlob(0) : null;
        } catch (SQLiteException error) {
            return null;
        }
    }

    static String imageType(byte[] data) {
        if (data.length > 12) {
            if ((data[0] & 0xFF) == 0x89 && data[1] == 'P') {
                return "image/png";
            }
            if ((data[0] & 0xFF) == 0xFF && (data[1] & 0xFF) == 0xD8) {
                return "image/jpeg";
            }
            if (data[0] == 'R' && data[1] == 'I' && data[8] == 'W' && data[9] == 'E') {
                return "image/webp";
            }
        }
        return null;
    }

    private static void check(File candidate) throws MapException {
        try (SQLiteDatabase opened = open(candidate);
                Cursor cursor = opened.rawQuery("SELECT tile_data FROM tiles LIMIT 1", null)) {
            if (!cursor.moveToFirst()) {
                throw new MapException("That map file has no tiles in it.");
            }
            if (imageType(cursor.getBlob(0)) == null) {
                throw new MapException(
                        "That is a vector map. This app needs a raster (image) MBTiles file.");
            }
        } catch (SQLiteException error) {
            throw new MapException("That is not an MBTiles map file.");
        }
    }

    private synchronized void openIfPresent() {
        database = null;
        if (!file.exists()) {
            return;
        }
        try {
            database = open(file);
            version = file.lastModified();
        } catch (SQLiteException error) {
            database = null;
        }
    }

    private void close() {
        if (database != null) {
            database.close();
            database = null;
        }
    }

    private static SQLiteDatabase open(File source) {
        // The default error handler deletes a file it cannot read. This one leaves it.
        return SQLiteDatabase.openDatabase(
                source.getPath(),
                null,
                SQLiteDatabase.OPEN_READONLY | SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                new android.database.DatabaseErrorHandler() {
                    @Override
                    public void onCorruption(SQLiteDatabase damaged) {
                    }
                });
    }

    private String metadata(String name) {
        try (Cursor cursor = database.rawQuery(
                "SELECT value FROM metadata WHERE name = ?", new String[] {name})) {
            return cursor.moveToFirst() && !cursor.isNull(0) ? cursor.getString(0) : "";
        } catch (SQLiteException error) {
            return "";
        }
    }
}

package com.offroadcommand.display;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.location.GnssStatus;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;

import org.json.JSONException;
import org.json.JSONObject;

/** Reads the unit's GPS and reports each change as one JSON object. */
final class GpsSource {

    interface Listener {
        void onGps(String json);
    }

    private final Context context;
    private final LocationManager manager;
    private final Listener listener;

    private boolean running;
    private int satellitesUsed;
    private int satellitesSeen;

    GpsSource(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
        manager = (LocationManager) context.getSystemService(Context.LOCATION_SERVICE);
    }

    boolean hasPermission() {
        return context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
    }

    void start() {
        report(null);
        if (running || !hasPermission() || !hasGps()) {
            return;
        }
        try {
            manager.requestLocationUpdates(
                    LocationManager.GPS_PROVIDER, 500, 0, locationListener);
            manager.registerGnssStatusCallback(statusCallback);
            running = true;
        } catch (SecurityException | IllegalArgumentException error) {
            report(null);
        }
    }

    void stop() {
        if (running) {
            manager.removeUpdates(locationListener);
            manager.unregisterGnssStatusCallback(statusCallback);
            running = false;
        }
    }

    boolean hasGps() {
        return manager != null
                && manager.getAllProviders().contains(LocationManager.GPS_PROVIDER);
    }

    private String state() {
        if (!hasGps()) {
            return "missing";
        }
        if (!hasPermission()) {
            return "denied";
        }
        return manager.isProviderEnabled(LocationManager.GPS_PROVIDER) ? "on" : "off";
    }

    private void report(Location location) {
        JSONObject json = new JSONObject();
        try {
            json.put("state", state());
            json.put("satellitesUsed", satellitesUsed);
            json.put("satellitesSeen", satellitesSeen);
            if (location != null) {
                json.put("latitude", location.getLatitude());
                json.put("longitude", location.getLongitude());
                json.put("speed", location.hasSpeed() ? location.getSpeed() : 0);
                if (location.hasBearing()) {
                    json.put("bearing", location.getBearing());
                }
            }
        } catch (JSONException error) {
            return;
        }
        listener.onGps(json.toString());
    }

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            report(location);
        }

        @Override
        public void onProviderEnabled(String provider) {
            report(null);
        }

        @Override
        public void onProviderDisabled(String provider) {
            report(null);
        }

        // Android 8 and 9 still call this, and it has no default there.
        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
        }
    };

    private final GnssStatus.Callback statusCallback = new GnssStatus.Callback() {
        @Override
        public void onSatelliteStatusChanged(GnssStatus status) {
            int used = 0;
            for (int i = 0; i < status.getSatelliteCount(); i++) {
                if (status.usedInFix(i)) {
                    used++;
                }
            }
            if (used != satellitesUsed || status.getSatelliteCount() != satellitesSeen) {
                satellitesUsed = used;
                satellitesSeen = status.getSatelliteCount();
                report(null);
            }
        }
    };
}

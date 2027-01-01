package com.offroadcommand.display;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;

import java.io.File;

/**
 * Keeps trips recording while another app is on the screen.
 *
 * Android only lets an app read GPS in the background from a service like this
 * one, which shows a notification. It starts with the app and ends when the
 * app is closed from the recent apps list.
 */
public final class TripService extends Service {

    private static final String CHANNEL = "trips";
    private static final long TICK_MS = 15000;
    /** Worse fixes than this draw spikes on the map. */
    private static final float MAX_ERROR_METERS = 50;

    private static TripRecorder recorder;

    private LocationManager manager;
    private HandlerThread thread;
    private Handler handler;

    /** The one recorder, shared by this service and the page. */
    static synchronized TripRecorder recorder(Context context) {
        if (recorder == null) {
            recorder = new TripRecorder(new File(context.getFilesDir(), "trips"),
                    System.currentTimeMillis(), SystemClock.elapsedRealtime());
        }
        return recorder;
    }

    /** Call while the app is on screen: Android refuses it from the background. */
    static void start(Context context) {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            context.startForegroundService(new Intent(context, TripService.class));
        } catch (IllegalStateException error) {
            // Not on screen after all. The next onResume tries again.
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            startForeground(1, notification());
        } catch (SecurityException | IllegalStateException error) {
            // Location was just taken away.
            stopSelf();
            return START_NOT_STICKY;
        }
        if (thread == null) {
            listen();
        }
        // Android would restart this without GPS access, so let the app do it.
        return START_NOT_STICKY;
    }

    private void listen() {
        final TripRecorder trips = recorder(this);
        // Saving a trip can take a moment, so keep it off the main thread.
        thread = new HandlerThread("trips");
        thread.start();
        handler = new Handler(thread.getLooper());
        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                trips.onTick(SystemClock.elapsedRealtime());
                handler.postDelayed(this, TICK_MS);
            }
        }, TICK_MS);

        manager = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        try {
            manager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000, 0,
                    locationListener, thread.getLooper());
        } catch (SecurityException | IllegalArgumentException error) {
            // No GPS on this unit, or not allowed.
            stopSelf();
        }
    }

    @Override
    public void onDestroy() {
        if (thread != null) {
            manager.removeUpdates(locationListener);
            thread.quitSafely();
        }
        super.onDestroy();
    }

    @Override
    public void onTaskRemoved(Intent intent) {
        stopSelf();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private Notification notification() {
        NotificationChannel channel = new NotificationChannel(
                CHANNEL, "Trip recording", NotificationManager.IMPORTANCE_LOW);
        getSystemService(NotificationManager.class).createNotificationChannel(channel);
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
        return new Notification.Builder(this, CHANNEL)
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("OffRoad Command")
                .setContentText("Recording trips when the car moves")
                .setContentIntent(open)
                .setOngoing(true)
                .build();
    }

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location location) {
            if (location.hasAccuracy() && location.getAccuracy() > MAX_ERROR_METERS) {
                return;
            }
            recorder(TripService.this).onFix(location.getTime(),
                    location.getLatitude(), location.getLongitude(),
                    location.hasSpeed() ? location.getSpeed() : 0,
                    SystemClock.elapsedRealtime());
        }

        // Android 8 to 10 call these, and they have no default there.
        @Override
        public void onProviderEnabled(String provider) {
        }

        @Override
        public void onProviderDisabled(String provider) {
        }

        @Override
        public void onStatusChanged(String provider, int status, Bundle extras) {
        }
    };
}

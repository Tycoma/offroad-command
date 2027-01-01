package com.offroadcommand.display;

import android.service.notification.NotificationListenerService;

/**
 * Android only shows an app what is playing if it has notification access, and
 * only gives that to an app with a service like this. It reads no notifications.
 */
public final class MediaListener extends NotificationListenerService {
}

package io.legacy.localsend;

import android.annotation.TargetApi;
import android.app.Notification;
import android.os.Build;

/**
 * Compatibility helpers for notification APIs that are only available from API 16.
 *
 * Notification.Builder.build() and Notification.BigTextStyle were added in API 16,
 * while this app still supports API 14. The API 16 references are isolated in a
 * nested class so old runtimes only resolve them when that branch is actually used.
 */
public final class NotificationCompatLite {
    private NotificationCompatLite() {
    }

    /**
     * Returns the built notification. API 11-15 provide getNotification(); build()
     * is the post-API-16 replacement.
     */
    @SuppressWarnings("deprecation")
    public static Notification build(Notification.Builder builder) {
        if (Build.VERSION.SDK_INT >= 16) {
            return Api16.build(builder);
        }
        return builder.getNotification();
    }

    /** Applies the expanded-text style when the platform supports it. */
    public static void applyBigTextStyle(Notification.Builder builder, CharSequence text) {
        if (Build.VERSION.SDK_INT >= 16) {
            Api16.applyBigTextStyle(builder, text);
        }
    }

    @TargetApi(16)
    private static final class Api16 {
        private Api16() {
        }

        static Notification build(Notification.Builder builder) {
            return builder.build();
        }

        static void applyBigTextStyle(Notification.Builder builder, CharSequence text) {
            builder.setStyle(new Notification.BigTextStyle().bigText(text));
        }
    }
}

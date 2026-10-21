package com.bloodsync.data.notification

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.bloodsync.MainActivity
import com.bloodsync.R
import com.bloodsync.data.model.NotificationType
import com.bloodsync.service.EmergencySirenService

object NotificationHelper {

    const val CHANNEL_EMERGENCY = "channel_emergency_alerts"
    const val CHANNEL_APPOINTMENTS = "channel_appointments"
    const val CHANNEL_HEALTH = "channel_health_eligibility"
    const val CHANNEL_CERTIFICATES = "channel_certificates"

    fun createNotificationChannels(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

            // 1. Emergency Channel (High Importance with Heads-up vibration and alarm audio)
            val emergencyChannel = NotificationChannel(
                CHANNEL_EMERGENCY,
                "Emergency Blood Requests",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Urgent alerts for emergency blood requests near you"
                enableVibration(true)
                vibrationPattern = longArrayOf(0, 400, 200, 400)
                try {
                    val soundUri = Uri.parse("android.resource://" + context.packageName + "/" + R.raw.emergency_siren)
                    val audioAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ALARM)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    setSound(soundUri, audioAttrs)
                } catch (_: Exception) {}
            }

            // 2. Appointments Channel
            val appointmentChannel = NotificationChannel(
                CHANNEL_APPOINTMENTS,
                "Donation Appointments",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Reminders for scheduled donation appointments"
            }

            // 3. Health & Eligibility Channel
            val healthChannel = NotificationChannel(
                CHANNEL_HEALTH,
                "Eligibility & Health Updates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Updates on your donation eligibility and health milestones"
            }

            // 4. Certificates Channel
            val certificateChannel = NotificationChannel(
                CHANNEL_CERTIFICATES,
                "Appreciation Certificates",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Notifies when your verified donation certificates are ready"
            }

            notificationManager.createNotificationChannels(
                listOf(emergencyChannel, appointmentChannel, healthChannel, certificateChannel)
            )
        }
    }

    /**
     * Posts a system status-bar notification.
     *
     * @param extras Optional FCM data map. For EMERGENCY notifications this should contain
     *               requestId, bloodGroup, hospital, patient, units, urgency, emergencyLat,
     *               emergencyLon so that tapping the notification deep-links into
     *               EmergencyLiveTrackingScreen for the correct emergency request rather than
     *               just opening the app home screen.
     */
    fun sendSystemNotification(
        context: Context,
        notificationId: Int,
        title: String,
        message: String,
        type: NotificationType,
        extras: Map<String, String> = emptyMap()
    ) {
        // Emergency siren notifications are strictly for Blood Banks; regular users should never receive them
        if (type == NotificationType.EMERGENCY) {
            val prefs = try {
                context.getSharedPreferences("bloodsync_prefs", Context.MODE_PRIVATE)
            } catch (_: Exception) { null }
            val profileJson = prefs?.getString("user_profile_json", null)
            val role = try {
                if (!profileJson.isNullOrBlank()) org.json.JSONObject(profileJson).optString("role", "user") else "user"
            } catch (_: Exception) { "user" }
            if (role != "blood_bank") {
                android.util.Log.d("NotificationHelper", "Suppressing emergency system notification because active user is not blood_bank ($role)")
                return
            }
        }

        // If Android 13+, check POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ActivityCompat.checkSelfPermission(
                    context,
                    Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                // Permission not granted; in-app notification center will still store it
                return
            }
        }

        val channelId = when (type) {
            NotificationType.EMERGENCY -> CHANNEL_EMERGENCY
            NotificationType.APPOINTMENT -> CHANNEL_APPOINTMENTS
            NotificationType.ELIGIBILITY -> CHANNEL_HEALTH
            NotificationType.CERTIFICATE -> CHANNEL_CERTIFICATES
            NotificationType.SYSTEM -> CHANNEL_HEALTH
        }

        // Build the tap Intent and forward all FCM data extras so MainActivity can
        // read requestId (and other fields) to navigate to the correct emergency screen
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            extras.forEach { (key, value) -> putExtra(key, value) }
        }

        val pendingIntent = PendingIntent.getActivity(
            context,
            notificationId, // Use notificationId as request code to keep PendingIntents distinct
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val publicNotification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.bloodsync.R.mipmap.ic_launcher)
            .setContentTitle("BloodSync Alert")
            .setContentText("You have a new confidential update.")
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)
            .build()

        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(com.bloodsync.R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(message)
            .setStyle(NotificationCompat.BigTextStyle().bigText(message))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPublicVersion(publicNotification)
            .setPriority(
                if (type == NotificationType.EMERGENCY)
                    NotificationCompat.PRIORITY_MAX
                else
                    NotificationCompat.PRIORITY_DEFAULT
            )
            .setContentIntent(pendingIntent)
            .setAutoCancel(true)

        if (type == NotificationType.EMERGENCY) {
            builder.setCategory(NotificationCompat.CATEGORY_ALARM)
            builder.setFullScreenIntent(pendingIntent, true)
            builder.addAction(
                com.bloodsync.R.mipmap.ic_launcher,
                "View Emergency Request",
                pendingIntent
            )
            val silenceIntent = Intent(context, EmergencySirenService::class.java).apply {
                action = EmergencySirenService.ACTION_STOP_SIREN
            }
            val silencePendingIntent = PendingIntent.getService(
                context,
                995,
                silenceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(
                android.R.drawable.ic_menu_close_clear_cancel,
                "Silence Siren",
                silencePendingIntent
            )
        }

        try {
            NotificationManagerCompat.from(context).notify(notificationId, builder.build())
        } catch (e: Exception) {
            android.util.Log.w("BloodSyncNotif", "Notice when posting system notification: ${e.message}")
        }
    }
}

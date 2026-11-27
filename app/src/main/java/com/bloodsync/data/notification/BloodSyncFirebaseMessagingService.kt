package com.bloodsync.data.notification

import android.content.Context
import android.util.Log
import com.bloodsync.data.emergency.EmergencyAlertManager
import com.bloodsync.data.model.EmergencyRequest
import com.bloodsync.data.model.EmergencyStatus
import com.bloodsync.data.model.NotificationType
import com.bloodsync.data.model.UrgencyLevel
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import org.json.JSONObject

/**
 * Service to handle incoming Firebase Cloud Messaging (FCM) push notifications
 * and token refreshes for real-time Emergency SOS broadcast alerts.
 */
class BloodSyncFirebaseMessagingService : FirebaseMessagingService() {

    private val tag = "BloodSyncFCM"

    /**
     * Called whenever a new FCM registration token is generated or refreshed.
     */
    override fun onNewToken(token: String) {
        super.onNewToken(token)
        Log.d(tag, "FCM registration token refreshed: $token")

        // Persist token in secure local preferences
        saveTokenLocally(token)

        // Sync token to Cloud Firestore for the logged-in donor
        syncTokenToFirestore(token)
    }

    /**
     * Called when a remote FCM push notification is received while the app is in foreground or background.
     *
     * The data payload dispatched by the backend contains:
     *   type, requestId, bloodGroup, hospital, patient, units, urgency, emergencyLat, emergencyLon, radarRadiusKm
     *
     * All fields are forwarded as Intent extras so MainActivity can deep-link into
     * EmergencyLiveTrackingScreen for the correct emergency — NOT scoped to the
     * local logged-in user's session.
     */
    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        super.onMessageReceived(remoteMessage)
        Log.d(tag, "FCM message received from: ${remoteMessage.from}")

        val data = remoteMessage.data
        val notification = remoteMessage.notification

        val prefs = applicationContext.getSharedPreferences("bloodsync_prefs", Context.MODE_PRIVATE)
        val isLoggedIn = prefs.getBoolean("is_logged_in", false)
        val registeredAt = prefs.getLong("registered_at", 0L)
        val profileJson = prefs.getString("user_profile_json", null)
        val userRole = try {
            if (!profileJson.isNullOrBlank()) JSONObject(profileJson).optString("role", "user") else "user"
        } catch (_: Exception) { "user" }
        val currentUserId = try {
            if (!profileJson.isNullOrBlank()) JSONObject(profileJson).optString("id", "") else ""
        } catch (_: Exception) { "" }

        // Drop messages if user is not currently logged in
        if (!isLoggedIn) {
            Log.d(tag, "Ignoring FCM message because user is not logged in")
            return
        }

        // Drop messages created or sent before registration
        val sentTime = remoteMessage.sentTime
        if (registeredAt > 0L && sentTime > 0L && sentTime < registeredAt) {
            Log.d(tag, "Ignoring past FCM message sent before registration")
            return
        }

        val typeStr = data["type"] ?: "EMERGENCY"
        val notificationType = try {
            NotificationType.valueOf(typeStr)
        } catch (_: Exception) {
            NotificationType.EMERGENCY
        }

        val requestId = data["requestId"] ?: ""
        val requesterId = data["userId"] ?: data["requesterId"] ?: ""
        val recipientId = data["recipientId"] ?: ""

        // RULE: Incoming Emergency SOS broadcast sirens and alerts are STRICTLY for Blood Banks.
        // Regular users (donors/patients) in User Portal must NEVER receive incoming SOS alerts or sirens!
        if (notificationType == NotificationType.EMERGENCY) {
            if (userRole != "blood_bank") {
                Log.d(tag, "Dropping incoming EMERGENCY broadcast FCM message because user is not blood_bank ($userRole)")
                return
            }
            if (currentUserId.isNotBlank() && requesterId == currentUserId) {
                Log.d(tag, "Dropping self-created emergency alert for blood bank")
                return
            }
        }

        // For targeted non-emergency notifications (e.g. accepted, cancelled, appointment reminders),
        // ensure the message is meant for this user if a recipientId is specified.
        if (recipientId.isNotBlank() && currentUserId.isNotBlank() && recipientId != currentUserId) {
            Log.d(tag, "Ignoring FCM notification targeted for recipient: $recipientId (current: $currentUserId)")
            return
        }

        val title = notification?.title
            ?: data["title"]
            ?: if (notificationType == NotificationType.EMERGENCY) "🚨 Emergency Blood Alert!" else "BloodSync Notification"

        val body = notification?.body
            ?: data["body"]
            ?: data["message"]
            ?: if (notificationType == NotificationType.EMERGENCY) "Urgent blood request broadcast in your area. Tap to view details." else "You have an update."

        // Each unique emergency gets its own system notification slot via requestId hash
        val notificationId = if (requestId.isNotBlank()) requestId.hashCode() else System.currentTimeMillis().toInt()

        // If this is an emergency request, trigger EmergencyAlertManager ONLY for Blood Bank portal
        if (userRole == "blood_bank" && (notificationType == NotificationType.EMERGENCY || requestId.isNotBlank())) {
            val emergencyReq = EmergencyRequest(
                id = requestId.ifBlank { "emg_" + System.currentTimeMillis() },
                patientName = data["patient"] ?: data["patientName"] ?: "Emergency Patient",
                bloodGroupNeeded = data["bloodGroup"] ?: data["bloodGroupNeeded"] ?: "O+",
                unitsRequired = (data["units"] ?: data["unitsRequired"] ?: "1").toIntOrNull() ?: 1,
                hospitalName = data["hospital"] ?: data["hospitalName"] ?: "Medical Center",
                hospitalAddress = data["hospitalAddress"] ?: "",
                contactPhone = data["contactPhone"] ?: "",
                urgencyLevel = try {
                    UrgencyLevel.valueOf(data["urgency"] ?: data["urgencyLevel"] ?: "IMMEDIATE")
                } catch (_: Exception) {
                    UrgencyLevel.IMMEDIATE
                },
                status = EmergencyStatus.BROADCASTING,
                additionalNotes = data["notes"] ?: data["additionalNotes"] ?: "",
                requestedAt = data["requestedAt"] ?: "Just now",
                donorsNotifiedCount = 1,
                responders = emptyList(),
                latitude = data["emergencyLat"]?.toDoubleOrNull(),
                longitude = data["emergencyLon"]?.toDoubleOrNull(),
                requesterId = requesterId
            )

            EmergencyAlertManager.onNewEmergencyArrived(
                context = applicationContext,
                request = emergencyReq,
                isAppInForeground = false
            )
        }

        // Dispatch heads-up notification with full-screen intent & action buttons
        NotificationHelper.sendSystemNotification(
            context = applicationContext,
            notificationId = notificationId,
            title = title,
            message = body,
            type = notificationType,
            extras = data
        )
    }

    private fun saveTokenLocally(token: String) {
        try {
            val prefs = applicationContext.getSharedPreferences("bloodsync_fcm_prefs", Context.MODE_PRIVATE)
            prefs.edit().putString("fcm_token", token).apply()
        } catch (e: Exception) {
            Log.w(tag, "Could not save FCM token locally: ${e.message}")
        }
    }

    private fun syncTokenToFirestore(token: String) {
        val currentUserId = FirebaseAuth.getInstance().currentUser?.uid
        if (!currentUserId.isNullOrBlank()) {
            val db = FirebaseFirestore.getInstance()
            val tokenData = hashMapOf<String, Any>(
                "fcmToken" to token,
                "fcmTokenUpdatedAt" to FieldValue.serverTimestamp()
            )

            // Update users/{userId}
            db.collection("users").document(currentUserId)
                .set(tokenData, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(tag, "FCM token synced to users/$currentUserId")
                }
                .addOnFailureListener { e ->
                    Log.w(tag, "Failed to sync FCM token to users: ${e.message}")
                }

            val prefs = applicationContext.getSharedPreferences("bloodsync_prefs", Context.MODE_PRIVATE)
            val profileJson = prefs.getString("user_profile_json", null)
            var isEligibleDonorDoc = false
            if (!profileJson.isNullOrBlank()) {
                try {
                    val obj = JSONObject(profileJson)
                    val role = obj.optString("role", "user")
                    val isAvailableDonor = obj.optBoolean("isAvailableDonor", true)
                    isEligibleDonorDoc = role != "blood_bank" && isAvailableDonor
                } catch (_: Exception) {}
            }

            // Only update an existing donors/{userId} doc for actual available donors (never create a stub doc)
            if (isEligibleDonorDoc) {
                db.collection("donors").document(currentUserId)
                    .update(tokenData)
                    .addOnSuccessListener {
                        Log.d(tag, "FCM token synced to donors/$currentUserId")
                    }
                    .addOnFailureListener { e ->
                        Log.d(tag, "Skipped FCM token sync to donors/$currentUserId: ${e.message}")
                    }
            }
        }
    }
}

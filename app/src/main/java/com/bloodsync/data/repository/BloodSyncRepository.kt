package com.bloodsync.data.repository

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.bloodsync.data.firebase.FirebaseSyncService
import com.bloodsync.data.model.*
import com.bloodsync.data.notification.NotificationHelper
import com.bloodsync.util.ValidationHelper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ThemeMode {
    SYSTEM, // Fallback
    LIGHT,  // Light Mode
    DARK    // Dark Mode
}

class BloodSyncRepository(private val context: Context) {

    companion object {
        val DEFAULT_CENTRAL_BLOOD_BANK = BloodBank(
            id = "bb_central",
            name = "Central Blood Bank",
            address = "District Hospital Campus, Sector 12",
            distanceKm = 1.5,
            openHours = "24/7 Operations",
            phone = "+91 98250 12345",
            bloodStockStatus = "Adequate Stock: All Types"
        )
    }

    // Hardware-backed EncryptedSharedPreferences with reliable fallback to standard SharedPreferences
    private val fallbackPrefs: SharedPreferences = context.getSharedPreferences("bloodsync_prefs", Context.MODE_PRIVATE)
    private val prefs: SharedPreferences = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "bloodsync_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    } catch (e: Exception) {
        Log.e("BloodSyncSecurity", "Failed to initialize hardware-backed EncryptedSharedPreferences; falling back to private SharedPreferences", e)
        fallbackPrefs
    }

    // Firebase Cloud Sync Service
    val firebaseService: FirebaseSyncService = FirebaseSyncService(context)

    // Reactive Compose states for real-time UI updates (Default: LIGHT mode)
    private val _themeMode = mutableStateOf(
        try {
            val saved = prefs.getString("theme_mode", ThemeMode.LIGHT.name) ?: ThemeMode.LIGHT.name
            ThemeMode.valueOf(saved)
        } catch (_: Exception) {
            ThemeMode.LIGHT
        }
    )
    val themeMode: State<ThemeMode> = _themeMode

    fun setThemeMode(mode: ThemeMode) {
        _themeMode.value = mode
        prefs.edit().putString("theme_mode", mode.name).apply()
    }


    private val _userProfile = mutableStateOf(UserProfile())
    val userProfile: State<UserProfile> = _userProfile

    private val _donationHistory = mutableStateListOf<DonationRecord>()
    val donationHistory: List<DonationRecord> get() = _donationHistory.toList()

    private val _certificates = mutableStateListOf<Certificate>()
    val certificates: List<Certificate> get() = _certificates.toList()

    private val _emergencyRequests = mutableStateListOf<EmergencyRequest>()
    val emergencyRequests: List<EmergencyRequest> get() = _emergencyRequests.toList()

    private val _healthRecord = mutableStateOf(HealthRecord())
    val healthRecord: State<HealthRecord> = _healthRecord

    private val _appointments = mutableStateListOf<Appointment>()
    val appointments: List<Appointment>
        get() {
            val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
                ?: prefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
                ?: fallbackPrefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
                ?: prefs.getLong("registered_at", 0L).takeIf { it > 0L }
                ?: fallbackPrefs.getLong("registered_at", 0L)
            if (registeredAt <= 0L) return _appointments.toList()
            return _appointments.filter { apt ->
                if (apt.createdAtMillis in 1 until registeredAt) false
                else if (apt.createdAtMillis == 0L) false
                else true
            }
        }


    private val _bloodBanks = mutableStateListOf<BloodBank>()
    val bloodBanks: List<BloodBank> get() = _bloodBanks.toList()

    private val _donors = mutableStateListOf<UserProfile>()
    val donors: List<UserProfile> get() = _donors.toList()

    private val _notifications = mutableStateListOf<AppNotification>()
    val notifications: List<AppNotification> get() = _notifications.toList()

    private val _unreadNotificationCount = mutableIntStateOf(0)
    val unreadNotificationCount: State<Int> = _unreadNotificationCount

    private val _isUserLoggedIn = mutableStateOf(false)
    val isUserLoggedIn: State<Boolean> = _isUserLoggedIn

    // Blood Bank Inventory Live Reactive State
    private val _bloodStock = mutableStateMapOf<String, Int>()
    val bloodStock: Map<String, Int> get() = _bloodStock

    val bloodStockCapacities: Map<String, Int> = mapOf(
        "A+" to 400,
        "A-" to 100,
        "B+" to 300,
        "B-" to 80,
        "AB+" to 150,
        "AB-" to 60,
        "O+" to 450,
        "O-" to 120
    )

    init {
        // Initialize notification channels
        NotificationHelper.createNotificationChannels(context)

        // Safe migration flag check without wiping user credentials
        val hasClearedDummyData = prefs.getBoolean("has_cleared_dummy_data_v2", false) || fallbackPrefs.getBoolean("has_cleared_dummy_data_v2", false)
        if (!hasClearedDummyData) {
            prefs.edit().putBoolean("has_cleared_dummy_data_v2", true).apply()
            fallbackPrefs.edit().putBoolean("has_cleared_dummy_data_v2", true).apply()
        }

        // Purge any stale pre-filled emergency requests for clean user experience (v2.6.8)
        val hasPurgedStaleEmergencies = prefs.getBoolean("has_purged_stale_emergencies_v2_6_8", false)
        if (!hasPurgedStaleEmergencies) {
            prefs.edit().remove("emergency_json").putBoolean("has_purged_stale_emergencies_v2_6_8", true).apply()
        }

        // Load persisted local data
        loadFromPrefs()
        seedCommunityDataIfEmpty()
        updateUnreadCount()

        // Setup real-time Firebase listeners to sync with server
        setupFirebaseSync()

        // Re-attach listeners when Firebase anonymous auth or session is ready
        firebaseService.onAuthReadyListener = {
            setupFirebaseSync()
        }
    }

    private fun seedCommunityDataIfEmpty() {
        // Purge any lingering dummy/mock donors
        _donors.removeAll { it.id.startsWith("dn_") }

        // Purge dummy/mock emergencies so user starts completely clean and fills details themselves
        _emergencyRequests.removeAll { 
            it.patientName.contains("Jane Doe", ignoreCase = true) ||
            it.hospitalName.contains("Metro General", ignoreCase = true) ||
            it.patientName.equals("any one", ignoreCase = true) || 
            it.hospitalName.equals("no one", ignoreCase = true) ||
            it.id.startsWith("emg_dummy")
        }
        saveEmergencyToPrefs()

        // Purge legacy login/sign-in/registration/portal-connected notifications and duplicate push notifs
        var pushNotifSeen = false
        val removedDuplicates = _notifications.removeAll {
            val isLegacy = it.title.contains("Blood Bank Portal Connected", ignoreCase = true) ||
                    it.title.contains("Blood Bank Sign-In", ignoreCase = true) ||
                    it.title.contains("New Donor Registered!", ignoreCase = true)
            if (isLegacy) true
            else if (it.title.contains("Push Notifications Enabled", ignoreCase = true)) {
                if (pushNotifSeen) true else { pushNotifSeen = true; false }
            } else false
        }
        if (removedDuplicates) {
            updateUnreadCount()
            saveNotificationsToPrefs()
        }

        // Purge any dummy blood banks completely from memory and storage
        val hadDummyBanks = _bloodBanks.removeAll {
            it.id == "bb_city_lifeline" || it.id == "bb_red_cross_regional" ||
            it.name.contains("City Lifeline", ignoreCase = true) ||
            it.name.contains("Red Cross Regional", ignoreCase = true)
        }
        if (hadDummyBanks) {
            saveBloodBanksToPrefs()
        }

        // Ensure official default Central Blood Bank is always present in system
        if (_bloodBanks.isEmpty()) {
            _bloodBanks.add(DEFAULT_CENTRAL_BLOOD_BANK)
            saveBloodBanksToPrefs()
        }
    }

    private fun setupFirebaseSync() {
        // Listen to live Emergency SOS broadcasts from Firebase
        firebaseService.listenToEmergencyRequests { realList ->
            val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
                ?: prefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
                ?: prefs.getLong("registered_at", 0L)

            val cleanList = realList.filterNot {
                it.patientName.contains("Jane Doe", ignoreCase = true) ||
                it.hospitalName.contains("Metro General", ignoreCase = true) ||
                it.patientName.equals("any one", ignoreCase = true) ||
                it.hospitalName.equals("no one", ignoreCase = true) ||
                it.id.startsWith("emg_dummy")
            }.filter { req ->
                // User's own emergency request: always keep
                if (req.requesterId.isNotBlank() && req.requesterId == _userProfile.value.id) return@filter true

                // Only active BROADCASTING emergencies
                if (req.status != EmergencyStatus.BROADCASTING) return@filter false

                // If user registered at a specific time, exclude any request created prior to registration
                if (registeredAt > 0L) {
                    val reqTime = req.requestedAt.toLongOrNull() ?: req.createdAtMillis
                    reqTime >= registeredAt
                } else {
                    // For legacy sessions without explicit registration timestamp, only show active emergencies from last 24 hours
                    val now = System.currentTimeMillis()
                    val reqTime = req.requestedAt.toLongOrNull() ?: req.createdAtMillis
                    reqTime > 0L && (now - reqTime) <= 86400_000L
                }
            }

            // Check if any of MY requests just got fulfilled or cancelled
            realList.forEach { incomingReq ->
                if (incomingReq.requesterId == _userProfile.value.id) {
                    val oldReq = _emergencyRequests.find { it.id == incomingReq.id }
                    if (incomingReq.status == EmergencyStatus.FULFILLED && oldReq != null && oldReq.status != EmergencyStatus.FULFILLED) {
                        postNotification(
                            title = "✅ Request Accepted!",
                            message = "Good news! Your emergency blood request for ${incomingReq.patientName} (${incomingReq.bloodGroupNeeded}) has been accepted and fulfilled by a Blood Bank.",
                            type = NotificationType.SYSTEM,
                            targetScreen = "history",
                            recipientId = incomingReq.requesterId
                        )
                    } else if (incomingReq.status == EmergencyStatus.CANCELLED && oldReq != null && oldReq.status != EmergencyStatus.CANCELLED) {
                        postNotification(
                            title = "❌ Request Cancelled",
                            message = "Your emergency blood request for ${incomingReq.patientName} (${incomingReq.bloodGroupNeeded}) has been cancelled.",
                            type = NotificationType.SYSTEM,
                            targetScreen = "history",
                            recipientId = incomingReq.requesterId
                        )
                    }
                }
            }

            _emergencyRequests.clear()
            _emergencyRequests.addAll(cleanList)
            saveEmergencyToPrefs()

            // If logged in as Blood Bank, dispatch to EmergencyAlertManager for real-time alert & siren
            if (_userProfile.value.role == "blood_bank") {
                com.bloodsync.data.emergency.EmergencyAlertManager.onEmergencyRequestsBatchArrived(
                    context = context,
                    requests = cleanList,
                    isAppInForeground = true
                )
            }
        }

        // Listen to real Blood Banks from server
        firebaseService.listenToBloodBanks { realBanks ->
            if (realBanks.isNotEmpty()) {
                _bloodBanks.clear()
                _bloodBanks.addAll(realBanks)
                saveBloodBanksToPrefs()
            }
        }

        // Listen to verified donors directory
        firebaseService.listenToDonors { realDonors ->
            val validDonors = realDonors.filter {
                it.isAvailableDonor && it.role != "blood_bank" && it.bloodGroup.isNotBlank()
            }
            _donors.clear()
            _donors.addAll(validDonors)
        }

        // Listen to user's booked appointments from cloud
        val currentUid = firebaseService.getFirebaseAuth()?.currentUser?.uid ?: _userProfile.value.id
        val userRegisteredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
            ?: prefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
            ?: fallbackPrefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
            ?: prefs.getLong("registered_at", 0L).takeIf { it > 0L }
            ?: fallbackPrefs.getLong("registered_at", 0L)

        if (_userProfile.value.role == "blood_bank") {
            firebaseService.listenToBankAppointments(
                bankId = _userProfile.value.id,
                bankName = _userProfile.value.name
            ) { realAppointments ->
                val cleanBankApts = realAppointments.filter { apt ->
                    if (userRegisteredAt > 0L) {
                        if (apt.createdAtMillis in 1 until userRegisteredAt) return@filter false
                        if (apt.createdAtMillis == 0L) return@filter false
                    }
                    true
                }
                _appointments.clear()
                _appointments.addAll(cleanBankApts)
                saveAppointmentsToPrefs()
            }
        } else {
            firebaseService.listenToAppointments(
                filterPredicate = { cloudApt ->
                    val profile = _userProfile.value
                    val authUid = firebaseService.getFirebaseAuth()?.currentUser?.uid.orEmpty()
                    val myUid = authUid.ifBlank { profile.id }

                    // STRICT FILTER: If user registered at a specific time, exclude any appointment created before registration!
                    if (userRegisteredAt > 0L) {
                        if (cloudApt.createdAtMillis in 1 until userRegisteredAt) return@listenToAppointments false
                        if (cloudApt.createdAtMillis == 0L) return@listenToAppointments false
                    }

                    // 1. Locally known appointment ID or referenceCode (instant live match on this device!)
                    val matchesKnownLocal = _appointments.any { local ->
                        local.id == cloudApt.id || 
                        (local.referenceCode.isNotBlank() && local.referenceCode == cloudApt.referenceCode)
                    }

                    // 2. User ID match (Auth UID, Profile ID)
                    val matchesUserId = myUid.isNotBlank() && cloudApt.userId.isNotBlank() && 
                        (cloudApt.userId == myUid || cloudApt.userId == profile.id || cloudApt.userId == authUid)

                    // 3. Donor phone match
                    val cleanProfilePhone = profile.phone.filter { it.isDigit() }
                    val cleanCloudPhone = cloudApt.donorPhone.filter { it.isDigit() }
                    val matchesPhone = cleanProfilePhone.length >= 10 && cleanCloudPhone.length >= 10 &&
                        (cleanCloudPhone == cleanProfilePhone || cleanCloudPhone.takeLast(10) == cleanProfilePhone.takeLast(10))

                    matchesKnownLocal || matchesUserId || matchesPhone
                }
            ) { cloudAppointments ->
                val cleanAppointments = cloudAppointments.filter { cloudApt ->
                    if (userRegisteredAt > 0L) {
                        if (cloudApt.createdAtMillis in 1 until userRegisteredAt) return@filter false
                        if (cloudApt.createdAtMillis == 0L) return@filter false
                    }
                    true
                }
                var listModified = false
                if (userRegisteredAt > 0L) {
                    val removed = _appointments.removeAll { it.createdAtMillis in 1 until userRegisteredAt || it.createdAtMillis == 0L }
                    if (removed) listModified = true
                }
                cleanAppointments.forEach { cloudApt ->
                    val localIndex = _appointments.indexOfFirst {
                        it.id == cloudApt.id || (it.referenceCode.isNotBlank() && it.referenceCode == cloudApt.referenceCode)
                    }
                    if (localIndex != -1) {
                        val localApt = _appointments[localIndex]
                        if (localApt.status != cloudApt.status) {
                            val oldStatus = localApt.status
                            if (oldStatus == AppointmentStatus.UPCOMING && cloudApt.status != AppointmentStatus.UPCOMING) {
                                if (cloudApt.status == AppointmentStatus.COMPLETED) {
                                    postNotification(
                                        title = "🎉 Donation Completed!",
                                        message = "Your donation at ${cloudApt.bloodBankName} (Ref: ${cloudApt.referenceCode}) has been confirmed and marked completed. Thank you for saving lives!",
                                        type = NotificationType.APPOINTMENT,
                                        targetScreen = "appointment",
                                        targetId = cloudApt.id
                                    )
                                    handleDonationCompletion(cloudApt)
                                } else if (cloudApt.status == AppointmentStatus.CANCELLED) {
                                    postNotification(
                                        title = "⚠️ Appointment Cancelled",
                                        message = "Your appointment at ${cloudApt.bloodBankName} on ${cloudApt.date} (Ref: ${cloudApt.referenceCode}) was cancelled by the blood bank.",
                                        type = NotificationType.APPOINTMENT,
                                        targetScreen = "appointment",
                                        targetId = cloudApt.id
                                    )
                                }
                            }
                            _appointments[localIndex] = cloudApt
                            listModified = true
                        }
                    } else {
                        _appointments.add(0, cloudApt)
                        listModified = true
                    }
                }
                if (listModified) {
                    saveAppointmentsToPrefs()
                }
            }
        }

        if (currentUid.isNotBlank()) {
            firebaseService.listenToUserDonations(currentUid) { realDonations ->
                if (realDonations.isNotEmpty()) {
                    _donationHistory.clear()
                    _donationHistory.addAll(realDonations)
                    saveHistoryToPrefs()
                }
            }

            firebaseService.listenToUserCertificates(currentUid) { realCerts ->
                if (realCerts.isNotEmpty()) {
                    _certificates.clear()
                    _certificates.addAll(realCerts)
                    saveCertificatesToPrefs()
                }
            }

            // Sync FCM Token for logged-in user (only update /donors if user is an active donor)
            val syncDonorCollection = _userProfile.value.role != "blood_bank" && _userProfile.value.isAvailableDonor
            firebaseService.fetchAndSyncFcmToken(currentUid, syncDonorCollection = syncDonorCollection)
        }
    }

    fun clearLocalCache() {
        prefs.edit().clear().putBoolean("has_cleared_dummy_data_v2", true).apply()
        _donationHistory.clear()
        _certificates.clear()
        _appointments.clear()
        _emergencyRequests.clear()
        _notifications.clear()
        _donors.clear()
        _bloodBanks.clear()
        _userProfile.value = UserProfile()
        _healthRecord.value = HealthRecord()
        _isUserLoggedIn.value = false
        _themeMode.value = ThemeMode.LIGHT
        seedCommunityDataIfEmpty()
        updateUnreadCount()
    }

    // ==========================================
    // NOTIFICATION METHODS
    // ==========================================
    fun postNotification(
        title: String,
        message: String,
        type: NotificationType,
        targetScreen: String? = null,
        targetId: String? = null,
        recipientId: String = _userProfile.value.id
    ) {
        // Emergency broadcast alerts & sirens are strictly for the Blood Bank Portal
        if (type == NotificationType.EMERGENCY && _userProfile.value.role != "blood_bank") {
            Log.d("BloodSyncRepository", "Suppressing emergency broadcast notification for non-blood bank user")
            return
        }
        val notifId = UUID.randomUUID().toString()
        val timestamp = SimpleDateFormat("h:mm a", Locale.US).format(Date())
        val newNotif = AppNotification(
            id = notifId,
            title = title,
            message = message,
            timestamp = timestamp,
            type = type,
            isRead = false,
            targetScreen = targetScreen,
            targetId = targetId,
            recipientId = recipientId.ifBlank { _userProfile.value.id },
            createdAtMillis = System.currentTimeMillis()
        )
        _notifications.add(0, newNotif)
        updateUnreadCount()
        saveNotificationsToPrefs()

        NotificationHelper.sendSystemNotification(
            context = context,
            notificationId = notifId.hashCode(),
            title = title,
            message = message,
            type = type
        )
    }

    fun markNotificationAsRead(id: String) {
        val index = _notifications.indexOfFirst { it.id == id }
        if (index != -1) {
            _notifications[index] = _notifications[index].copy(isRead = true)
            updateUnreadCount()
            saveNotificationsToPrefs()
        }
    }

    fun markAllNotificationsAsRead() {
        for (i in _notifications.indices) {
            _notifications[i] = _notifications[i].copy(isRead = true)
        }
        updateUnreadCount()
        saveNotificationsToPrefs()
    }

    fun deleteNotification(id: String) {
        _notifications.removeAll { it.id == id }
        updateUnreadCount()
        saveNotificationsToPrefs()
    }

    fun clearAllNotifications() {
        _notifications.clear()
        updateUnreadCount()
        saveNotificationsToPrefs()
    }

    private fun updateUnreadCount() {
        _unreadNotificationCount.intValue = _notifications.count { !it.isRead }
    }

    // ==========================================
    // DONATION LOGGING & CERTIFICATE GENERATION
    // ==========================================
    fun logCompletedDonation(
        hospitalName: String,
        location: String,
        bloodGroup: String,
        units: Int,
        donationType: String,
        hemoglobin: Double,
        doctorName: String,
        notes: String
    ): DonationRecord {
        val recordId = "rec_" + UUID.randomUUID().toString().take(8)
        val certId = "cert_" + UUID.randomUUID().toString().take(8)
        val dateStr = SimpleDateFormat("MMM dd, yyyy", Locale.US).format(Date())
        val currentCount = _userProfile.value.totalDonations + 1
        val certCode = "BS-CERT-${SimpleDateFormat("yyyy", Locale.US).format(Date())}-${bloodGroup.take(2)}-${1000 + currentCount}"

        val newCert = Certificate(
            id = certId,
            certificateCode = certCode,
            donorName = if (_userProfile.value.name.isNotBlank()) _userProfile.value.name else "Verified Donor",
            bloodGroup = bloodGroup,
            donationDate = dateStr,
            donationCount = currentCount,
            donationMilestone = "${getOrdinal(currentCount)} Lifesaver Donation",
            hospitalName = hospitalName,
            units = units,
            verifiedBy = doctorName,
            issueDate = dateStr,
            qrVerificationCode = "VERIFIED-BS-AUTO-$certCode"
        )
        _certificates.add(0, newCert)

        val record = DonationRecord(
            id = recordId,
            date = dateStr,
            hospitalName = hospitalName,
            location = location,
            bloodGroup = bloodGroup,
            unitsDonated = units,
            donationType = donationType,
            status = DonationStatus.VERIFIED,
            certificateId = certId,
            hemoglobinRecorded = hemoglobin,
            bloodPressure = "120/80 mmHg",
            pulseRate = 72,
            doctorOrPhlebotomist = doctorName,
            notes = notes
        )
        _donationHistory.add(0, record)

        val updatedProfile = _userProfile.value.copy(
            totalDonations = currentCount,
            livesSaved = currentCount * 3
        )
        updateUserProfile(updatedProfile)

        val isoDateStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        _healthRecord.value = _healthRecord.value.copy(
            lastDonationDateString = isoDateStr
        )

        saveAllToPrefs()

        // Sync donation record and certificate to Firebase Cloud
        val uid = firebaseService.getFirebaseAuth()?.currentUser?.uid ?: _userProfile.value.id
        if (uid.isNotBlank()) {
            firebaseService.saveDonationRecord(uid, record)
            firebaseService.saveCertificate(uid, newCert)
        }

        postNotification(
            title = "🎉 Donation Verified & Logged",
            message = "Thank you! Your donation of $units unit(s) at $hospitalName has been recorded.",
            type = NotificationType.SYSTEM,
            targetScreen = "history"
        )
        postNotification(
            title = "🎖️ New Certificate Issued!",
            message = "Your certificate for ${getOrdinal(currentCount)} blood donation is ready.",
            type = NotificationType.CERTIFICATE,
            targetScreen = "certificate",
            targetId = certId
        )

        return record
    }

    fun addDonationRecord(
        hospitalName: String,
        location: String,
        bloodGroup: String,
        units: Int,
        donationType: String,
        hemoglobin: Double,
        doctorName: String,
        notes: String
    ): DonationRecord = logCompletedDonation(
        hospitalName = hospitalName,
        location = location,
        bloodGroup = bloodGroup,
        units = units,
        donationType = donationType,
        hemoglobin = hemoglobin,
        doctorName = doctorName,
        notes = notes
    )

    // ==========================================
    // EMERGENCY REQUEST METHODS (CONNECTED TO FIREBASE)
    // ==========================================
    fun createEmergencyRequest(
        patientName: String,
        bloodGroup: String,
        units: Int,
        hospitalName: String,
        hospitalAddress: String,
        contactPhone: String,
        urgencyLevel: UrgencyLevel,
        notes: String,
        latitude: Double? = null,
        longitude: Double? = null
    ): EmergencyRequest {
        val emgId = "emg_" + UUID.randomUUID().toString().take(8)
        val timeStr = System.currentTimeMillis().toString()

        val request = EmergencyRequest(
            id = emgId,
            patientName = patientName,
            bloodGroupNeeded = bloodGroup,
            unitsRequired = units,
            hospitalName = hospitalName,
            hospitalAddress = hospitalAddress,
            contactPhone = contactPhone,
            urgencyLevel = urgencyLevel,
            additionalNotes = notes,
            requestedAt = timeStr,
            status = EmergencyStatus.BROADCASTING,
            donorsNotifiedCount = 1,
            responders = emptyList(),
            latitude = latitude,
            longitude = longitude,
            requesterId = _userProfile.value.id
        )

        _emergencyRequests.add(0, request)
        saveEmergencyToPrefs()

        // Push directly to Firebase Firestore Cloud Server
        firebaseService.publishEmergencyRequest(request)

        return request
    }

    fun fulfillEmergencyRequest(id: String) {
        val index = _emergencyRequests.indexOfFirst { it.id == id }
        if (index != -1) {
            val updated = _emergencyRequests[index].copy(status = EmergencyStatus.FULFILLED)
            _emergencyRequests[index] = updated
            saveEmergencyToPrefs()
            firebaseService.publishEmergencyRequest(updated)

            postNotification(
                title = "✅ Request Fulfilled",
                message = "The blood requirement for ${updated.patientName} (${updated.bloodGroupNeeded}) was fulfilled successfully. Thank you for dispatching units!",
                type = NotificationType.SYSTEM,
                recipientId = _userProfile.value.id
            )
        }
    }

    fun cancelEmergencyRequest(id: String) {
        val index = _emergencyRequests.indexOfFirst { it.id == id }
        if (index != -1) {
            val updated = _emergencyRequests[index].copy(status = EmergencyStatus.CANCELLED)
            _emergencyRequests[index] = updated
            saveEmergencyToPrefs()
            firebaseService.publishEmergencyRequest(updated)

            postNotification(
                title = "❌ Request Cancelled",
                message = "Your emergency request for ${updated.patientName} (${updated.bloodGroupNeeded}) has been cancelled.",
                type = NotificationType.SYSTEM,
                recipientId = updated.requesterId
            )
        }
    }

    fun deleteEmergencyRequest(id: String) {
        _emergencyRequests.removeAll { it.id == id }
        saveEmergencyToPrefs()
        firebaseService.deleteEmergencyRequest(id)
    }

    fun updateEmergencyRequestDetails(
        id: String,
        patientName: String,
        hospitalName: String,
        hospitalAddress: String,
        contactPhone: String,
        notes: String
    ) {
        val index = _emergencyRequests.indexOfFirst { it.id == id }
        if (index != -1) {
            val updated = _emergencyRequests[index].copy(
                patientName = patientName,
                hospitalName = hospitalName,
                hospitalAddress = hospitalAddress,
                contactPhone = contactPhone,
                additionalNotes = notes
            )
            _emergencyRequests[index] = updated
            saveEmergencyToPrefs()
            firebaseService.publishEmergencyRequest(updated)

            postNotification(
                title = "✏️ Emergency Details Updated",
                message = "Details for emergency at $hospitalName have been updated.",
                type = NotificationType.SYSTEM
            )
        }
    }

    // ==========================================
    // EMERGENCY SOS RESPONSE METHODS
    // ==========================================
    fun respondToEmergency(
        requestId: String,
        status: String = "ACCEPTED",
        notes: String = "",
        onSuccess: () -> Unit = {},
        onFailure: (String) -> Unit = {}
    ) {
        val profile = _userProfile.value
        firebaseService.respondToEmergency(
            requestId = requestId,
            donorProfile = profile,
            status = status,
            notes = notes,
            onSuccess = {
                postNotification(
                    title = "🤝 Response Recorded",
                    message = "Thank you! The patient and medical staff have been notified of your response.",
                    type = NotificationType.SYSTEM
                )
                onSuccess()
            },
            onFailure = { e ->
                onFailure(e.localizedMessage ?: "Failed to record response.")
            }
        )
    }

    fun listenToEmergencyResponders(
        requestId: String,
        onUpdate: (List<EmergencyResponder>) -> Unit
    ) {
        firebaseService.listenToEmergencyResponders(requestId, onUpdate)
    }

    // ==========================================
    // HEALTH & ELIGIBILITY METHODS
    // ==========================================
    fun updateHealthRecord(record: HealthRecord) {
        _healthRecord.value = record
        saveHealthToPrefs()

        val result = record.calculateEligibility()
        if (result.status == EligibilityStatus.ELIGIBLE) {
            postNotification(
                title = "🩺 You Are Ready to Donate!",
                message = "Your health profile is in optimal condition. Help save lives today.",
                type = NotificationType.ELIGIBILITY,
                targetScreen = "health"
            )
        }
    }

    // ==========================================
    // APPOINTMENT SCHEDULING (CONNECTED TO FIREBASE)
    // ==========================================
    fun bookAppointment(
        bloodBank: BloodBank,
        date: String,
        timeSlot: String,
        donationType: String
    ): Appointment {
        val aptId = "apt_" + UUID.randomUUID().toString().take(8)
        val refCode = "BS-APT-" + (1000..9999).random()
        val currentProfile = _userProfile.value
        val currentUid = firebaseService.getFirebaseAuth()?.currentUser?.uid?.ifBlank { null }
            ?: currentProfile.id.ifBlank { null }
            ?: ("usr_" + UUID.randomUUID().toString().take(8))

        if (currentProfile.id.isBlank()) {
            _userProfile.value = currentProfile.copy(id = currentUid)
            saveProfileToPrefs()
        }

        val appointment = Appointment(
            id = aptId,
            bloodBankId = bloodBank.id,
            bloodBankName = bloodBank.name,
            bloodBankAddress = bloodBank.address,
            date = date,
            timeSlot = timeSlot,
            donationType = donationType,
            status = AppointmentStatus.UPCOMING,
            referenceCode = refCode,
            reminderEnabled = true,
            bookedAt = SimpleDateFormat("MMM dd, yyyy", Locale.US).format(Date()),
            userId = currentUid,
            donorName = currentProfile.name.ifBlank { "Voluntary Donor" },
            donorPhone = currentProfile.phone.ifBlank { "+91 98765 43210" },
            donorBloodGroup = currentProfile.bloodGroup.ifBlank { "All Types" },
            createdAtMillis = System.currentTimeMillis()
        )

        _appointments.add(0, appointment)
        saveAppointmentsToPrefs()

        // Sync with Firebase Cloud Server
        firebaseService.saveAppointment(appointment)

        // Ensure real-time snapshot listener is active immediately
        attachCloudListeners()

        postNotification(
            title = "📅 Appointment Scheduled!",
            message = "Booking confirmed at ${bloodBank.name} on $date at $timeSlot (Ref: $refCode).",
            type = NotificationType.APPOINTMENT,
            targetScreen = "appointment",
            targetId = aptId
        )

        return appointment
    }

    fun cancelAppointment(id: String) {
        val index = _appointments.indexOfFirst { it.id == id || (it.referenceCode.isNotBlank() && it.referenceCode == id) }
        if (index != -1) {
            val apt = _appointments[index]
            val updated = apt.copy(status = AppointmentStatus.CANCELLED)
            _appointments[index] = updated
            saveAppointmentsToPrefs()

            // Update status in Firestore
            firebaseService.updateAppointmentStatus(apt.id, AppointmentStatus.CANCELLED)

            postNotification(
                title = "Appointment Cancelled",
                message = "Booking reference ${apt.referenceCode} at ${apt.bloodBankName} was cancelled.",
                type = NotificationType.APPOINTMENT
            )
        }
    }

    fun completeAppointment(id: String) {
        val index = _appointments.indexOfFirst { it.id == id || (it.referenceCode.isNotBlank() && it.referenceCode == id) }
        if (index != -1) {
            val apt = _appointments[index]
            val updated = apt.copy(status = AppointmentStatus.COMPLETED)
            _appointments[index] = updated
            saveAppointmentsToPrefs()

            // Update status in Firestore
            firebaseService.updateAppointmentStatus(apt.id, AppointmentStatus.COMPLETED)

            postNotification(
                title = "✅ Donation Completed!",
                message = "Appointment reference ${apt.referenceCode} for ${apt.donorName.ifBlank { "Donor" }} has been marked completed.",
                type = NotificationType.APPOINTMENT
            )
        }
    }

    private fun handleDonationCompletion(apt: Appointment) {
        val current = _userProfile.value
        val newDonations = current.totalDonations + 1
        val newLivesSaved = current.livesSaved + 3
        _userProfile.value = current.copy(
            totalDonations = newDonations,
            livesSaved = newLivesSaved
        )
        saveProfileToPrefs()
        firebaseService.saveUserProfile(_userProfile.value)

        // Update health record last donation date to today
        val todayStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        _healthRecord.value = _healthRecord.value.copy(lastDonationDateString = todayStr)
        saveHealthToPrefs()

        // Create donation record if not already recorded
        val alreadyRecorded = _donationHistory.any { it.hospitalName == apt.bloodBankName && it.date == apt.date }
        if (!alreadyRecorded) {
            val record = DonationRecord(
                id = "don_${UUID.randomUUID().toString().take(8)}",
                date = apt.date,
                hospitalName = apt.bloodBankName,
                location = apt.bloodBankAddress,
                bloodGroup = current.bloodGroup.ifBlank { apt.donorBloodGroup.ifBlank { "" } },
                unitsDonated = 1,
                donationType = apt.donationType,
                status = DonationStatus.VERIFIED,
                certificateId = "cert_${UUID.randomUUID().toString().take(8)}",
                hemoglobinRecorded = _healthRecord.value.hemoglobinGPerDl,
                bloodPressure = "${_healthRecord.value.systolicBp}/${_healthRecord.value.diastolicBp} mmHg",
                pulseRate = _healthRecord.value.pulseBpm,
                doctorOrPhlebotomist = "Blood Center Officer",
                notes = "Completed appointment Ref: ${apt.referenceCode}"
            )
            _donationHistory.add(0, record)
            saveHistoryToPrefs()
            val uid = firebaseService.getFirebaseAuth()?.currentUser?.uid ?: current.id
            if (uid.isNotBlank()) {
                firebaseService.saveUserDonation(uid, record)
            }
        }
    }

    fun rescheduleAppointment(id: String, newDate: String, newTimeSlot: String) {
        val index = _appointments.indexOfFirst { it.id == id || (it.referenceCode.isNotBlank() && it.referenceCode == id) }
        if (index != -1) {
            val apt = _appointments[index]
            val updated = apt.copy(
                date = newDate,
                timeSlot = newTimeSlot,
                status = AppointmentStatus.UPCOMING
            )
            _appointments[index] = updated
            saveAppointmentsToPrefs()
            firebaseService.saveAppointment(updated)

            postNotification(
                title = "📅 Appointment Rescheduled",
                message = "New appointment date: $newDate at $newTimeSlot at ${apt.bloodBankName}.",
                type = NotificationType.APPOINTMENT
            )
        }
    }

    // ==========================================
    // USER PROFILE & DONOR REGISTRATION
    // ==========================================
    fun updateUserProfile(profile: UserProfile) {
        _userProfile.value = profile
        _healthRecord.value = _healthRecord.value.copy(age = profile.age, gender = profile.gender)
        saveProfileToPrefs()
        saveHealthToPrefs()
        // Sync user profile and donor status to Firebase Cloud Server
        firebaseService.saveUserProfile(profile)
    }

    fun registerDonor(profile: UserProfile) {
        val now = System.currentTimeMillis()
        val cleanProfile = profile.copy(registeredAt = now)

        // Clean slate for new donor: wipe past notifications, appointments, emergency requests, donation records
        _notifications.clear()
        _unreadNotificationCount.intValue = 0
        _appointments.clear()
        _emergencyRequests.clear()
        _donationHistory.clear()
        _certificates.clear()

        prefs.edit()
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_${cleanProfile.id}", now)
            .apply()

        fallbackPrefs.edit()
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_${cleanProfile.id}", now)
            .apply()

        com.bloodsync.data.emergency.EmergencyAlertManager.reset(context)

        if (!_donors.any { it.phone == cleanProfile.phone && cleanProfile.phone.isNotBlank() }) {
            _donors.add(0, cleanProfile)
        }
        updateUserProfile(cleanProfile)

        // 1. Direct registration to Firebase Firestore Cloud
        firebaseService.registerNewDonorInCloud(cleanProfile)
        attachCloudListeners()
    }

    fun addBloodBank(bloodBank: BloodBank) {
        val existingIndex = _bloodBanks.indexOfFirst { it.name.equals(bloodBank.name, ignoreCase = true) || it.id == bloodBank.id }
        if (existingIndex == -1) {
            _bloodBanks.add(bloodBank)
        } else {
            _bloodBanks[existingIndex] = bloodBank
        }
        saveBloodBanksToPrefs()
        firebaseService.saveBloodBank(bloodBank)
    }

    /**
     * Authenticates with Firebase Auth using email and password, preventing unverified password bypass.
     */
    fun signInWithEmailAndPassword(
        email: String,
        pass: String,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val auth = firebaseService.getFirebaseAuth() ?: com.google.firebase.auth.FirebaseAuth.getInstance()
        if (auth != null) {
            try {
                val cleanEmail = email.trim().lowercase()
                val cleanPass = pass.trim()
                if (cleanEmail.isBlank() || !ValidationHelper.isValidGmail(cleanEmail)) {
                    onFailure("Invalid email format! Only @gmail.com is allowed (e.g. name@gmail.com).")
                    return
                }
                if (cleanPass.length < 6) {
                    onFailure("Password must be at least 6 characters.")
                    return
                }
                auth.signInWithEmailAndPassword(cleanEmail, cleanPass)
                    .addOnSuccessListener { authResult ->
                        val user = authResult.user
                        if (user != null && !user.isEmailVerified) {
                            auth.signOut()
                            onFailure("Please verify your email before logging in. A verification link was sent to your email.")
                            return@addOnSuccessListener
                        }
                        val uid = user?.uid ?: ""

                        // STRICT REQUIREMENT: Verify in Firebase Database (Firestore) that this donor is registered
                        firebaseService.findRegisteredDonor(cleanEmail, uid) { cloudProfile ->
                            val cachedDonorJson = prefs.getString("registered_donor_$cleanEmail", null)
                                ?: fallbackPrefs.getString("registered_donor_$cleanEmail", null)
                            val hasLocalRecord = !cachedDonorJson.isNullOrBlank() || _donors.any { it.email.trim().equals(cleanEmail, ignoreCase = true) }

                            if (cloudProfile != null || hasLocalRecord) {
                                // Verified in Firebase Database: Registered donor!
                                val finalProfile = cloudProfile ?: (if (!cachedDonorJson.isNullOrBlank()) {
                                    try {
                                        val obj = JSONObject(cachedDonorJson)
                                        UserProfile(
                                            id = uid.ifBlank { obj.optString("id", UUID.randomUUID().toString()) },
                                            name = obj.optString("name", "Donor"),
                                            email = cleanEmail,
                                            phone = obj.optString("phone", ""),
                                            bloodGroup = obj.optString("bloodGroup", ""),
                                            city = obj.optString("city", ""),
                                            address = obj.optString("address", ""),
                                            gender = obj.optString("gender", ""),
                                            dob = obj.optString("dob", ""),
                                            age = obj.optInt("age", 25),
                                            role = obj.optString("role", "user"),
                                            registeredAt = obj.optLong("registeredAt", System.currentTimeMillis())
                                        )
                                    } catch (_: Exception) { null }
                                } else null) ?: UserProfile(
                                    id = uid,
                                    name = cleanEmail.substringBefore("@").replace(".", " "),
                                    email = cleanEmail,
                                    role = "user",
                                    registeredAt = System.currentTimeMillis()
                                )

                                _userProfile.value = finalProfile
                                _isUserLoggedIn.value = true
                                prefs.edit().putBoolean("is_logged_in", true).apply()
                                fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
                                saveProfileToPrefs()
                                loadAppointmentsFromPrefs(uid)
                                attachCloudListeners()
                                onSuccess()
                            } else {
                                // NOT in Firebase Database: New user / uncompleted donor registration!
                                try {
                                    auth.signOut()
                                } catch (_: Exception) {}
                                _isUserLoggedIn.value = false
                                prefs.edit().putBoolean("is_logged_in", false).apply()
                                fallbackPrefs.edit().putBoolean("is_logged_in", false).apply()
                                onFailure("This Gmail is not registered. Please create an account and register first before signing in.")
                            }
                        }
                    }
                    .addOnFailureListener { e ->
                        Log.w("BloodSyncAuth", "Sign in failure: ${e.message}")
                        val userFriendlyError = when {
                            e.message?.contains("password", ignoreCase = true) == true -> "Incorrect password. Please try again."
                            e.message?.contains("user-not-found", ignoreCase = true) == true ||
                            e.message?.contains("invalid-credential", ignoreCase = true) == true ||
                            e.message?.contains("INVALID_LOGIN_CREDENTIALS", ignoreCase = true) == true -> "This Gmail is not registered. Please create an account and register first before signing in."
                            e.message?.contains("network", ignoreCase = true) == true -> "Network connection error. Please check your internet connection."
                            else -> "This Gmail is not registered. Please create an account and register first before signing in."
                        }
                        onFailure(userFriendlyError)
                    }
            } catch (e: Throwable) {
                Log.e("BloodSyncAuth", "Unexpected error in signInWithEmailAndPassword", e)
                onFailure(e.localizedMessage ?: "Failed to sign in. Please check your email and password.")
            }
        } else {
            onFailure("Firebase Authentication service is initializing. Please try again.")
        }
    }

    /**
     * Registers a new donor account with Firebase Auth credentials.
     */
    fun registerDonorWithCredentials(
        profile: UserProfile,
        pass: String,
        onVerificationSent: (String) -> Unit,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val auth = firebaseService.getFirebaseAuth()
        if (auth != null && profile.email.isNotBlank()) {
            try {
                val cleanEmail = profile.email.trim()
                val cleanPass = pass.trim()
                if (cleanEmail.isBlank() || !ValidationHelper.isValidGmail(cleanEmail)) {
                    onFailure("Invalid email format! Only @gmail.com is allowed (e.g. name@gmail.com).")
                    return
                }
                if (cleanPass.length < 6) {
                    onFailure("Password must be at least 6 characters.")
                    return
                }
                auth.createUserWithEmailAndPassword(cleanEmail, cleanPass)
                    .addOnSuccessListener { result ->
                        val user = result.user
                        user?.sendEmailVerification()
                        
                        val uid = user?.uid ?: profile.id
                        val updatedProfile = profile.copy(id = uid)
                        registerDonor(updatedProfile) // Save locally and to cloud
                        firebaseService.registerNewDonorInCloud(
                            profile = updatedProfile,
                            onSuccess = {
                                try { auth.signOut() } catch (_: Exception) {}
                            },
                            onFailure = {
                                try { auth.signOut() } catch (_: Exception) {}
                            }
                        )
                        onVerificationSent("Registration successful! A verification link has been sent to your email. Please verify before signing in.")
                    }
                    .addOnFailureListener { e ->
                        Log.w("BloodSyncAuth", "User registration notice: ${e.message}")
                        if (e.message?.contains("email-already-in-use", ignoreCase = true) == true) {
                            onFailure("This email is already registered. Please sign in with your password.")
                        } else {
                            onFailure(e.localizedMessage ?: "Failed to create donor account.")
                        }
                    }
            } catch (e: Throwable) {
                Log.e("BloodSyncAuth", "Unexpected error in registerDonorWithCredentials", e)
                onFailure(e.localizedMessage ?: "Failed to create donor account.")
            }
        } else {
            registerDonor(profile)
            _isUserLoggedIn.value = true
            prefs.edit().putBoolean("is_logged_in", true).apply()
            fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
            onSuccess()
        }
    }

    fun loginUser(name: String, email: String, phone: String, bloodGroup: String) {
        val now = System.currentTimeMillis()
        val id = "usr_" + UUID.randomUUID().toString().take(8)
        val profile = UserProfile(
            id = id,
            name = name,
            email = email,
            phone = phone,
            bloodGroup = bloodGroup,
            isAvailableDonor = true,
            registeredAt = now
        )
        // Clean slate
        _notifications.clear()
        _unreadNotificationCount.intValue = 0
        _appointments.clear()
        _emergencyRequests.clear()
        _donationHistory.clear()
        _certificates.clear()

        prefs.edit()
            .putBoolean("is_logged_in", true)
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_$id", now)
            .apply()

        fallbackPrefs.edit()
            .putBoolean("is_logged_in", true)
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_$id", now)
            .apply()

        com.bloodsync.data.emergency.EmergencyAlertManager.reset(context)

        _userProfile.value = profile
        _isUserLoggedIn.value = true
        saveProfileToPrefs()

        // Direct registration to Firebase Firestore Cloud
        firebaseService.registerNewDonorInCloud(profile)
        attachCloudListeners()
    }

    /**
     * Verifies that the Google account belongs to a previously registered donor before logging in.
     * If the account exists in Firebase Auth, Firestore database, or local cache, the user is logged in directly.
     * Only if the Gmail is completely new (unregistered) is onNotRegistered invoked to display the registration popup dialog.
     */
    fun verifyAndLoginGoogleDonor(
        displayName: String,
        email: String,
        firebaseUid: String?,
        isSignInMode: Boolean = false,
        hasExistingAuthAccount: Boolean = false,
        onSuccess: (UserProfile) -> Unit,
        onNotRegistered: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanEmail = email.trim().lowercase()

        // 1. Check current in-memory profile
        val currentProfile = _userProfile.value
        if (currentProfile.email.trim().equals(cleanEmail, ignoreCase = true) && cleanEmail.isNotBlank()) {
            val updated = if (!firebaseUid.isNullOrBlank()) currentProfile.copy(id = firebaseUid) else currentProfile
            _userProfile.value = updated
            _isUserLoggedIn.value = true
            prefs.edit().putBoolean("is_logged_in", true).apply()
            fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
            saveProfileToPrefs()
            loadAppointmentsFromPrefs(updated.id)
            attachCloudListeners()
            onSuccess(updated)
            return
        }

        // 2. Check permanent local registered donor cache for this email
        val cachedDonorJson = prefs.getString("registered_donor_$cleanEmail", null)
            ?: fallbackPrefs.getString("registered_donor_$cleanEmail", null)
            ?: (prefs.getString("last_known_donor_profile", null)?.takeIf {
                try {
                    JSONObject(it).optString("email").trim().equals(cleanEmail, ignoreCase = true)
                } catch (_: Exception) { false }
            })
            ?: (fallbackPrefs.getString("last_known_donor_profile", null)?.takeIf {
                try {
                    JSONObject(it).optString("email").trim().equals(cleanEmail, ignoreCase = true)
                } catch (_: Exception) { false }
            })
            ?: (prefs.getString("user_profile_json", null)?.takeIf {
                try {
                    JSONObject(it).optString("email").trim().equals(cleanEmail, ignoreCase = true)
                } catch (_: Exception) { false }
            })
            ?: (fallbackPrefs.getString("user_profile_json", null)?.takeIf {
                try {
                    JSONObject(it).optString("email").trim().equals(cleanEmail, ignoreCase = true)
                } catch (_: Exception) { false }
            })

        if (!cachedDonorJson.isNullOrBlank()) {
            try {
                val obj = JSONObject(cachedDonorJson)
                val cachedProfile = UserProfile(
                    id = if (!firebaseUid.isNullOrBlank()) firebaseUid else obj.optString("id", UUID.randomUUID().toString()),
                    name = if (displayName.isNotBlank() && displayName != "Google User") displayName else obj.optString("name", "Donor"),
                    email = cleanEmail,
                    phone = obj.optString("phone", ""),
                    bloodGroup = obj.optString("bloodGroup", ""),
                    city = obj.optString("city", ""),
                    address = obj.optString("address", ""),
                    gender = obj.optString("gender", ""),
                    dob = obj.optString("dob", ""),
                    age = obj.optInt("age", 25),
                    totalDonations = obj.optInt("totalDonations", 0),
                    livesSaved = obj.optInt("livesSaved", 0),
                    isAvailableDonor = obj.optBoolean("isAvailableDonor", true),
                    isNotificationEnabled = obj.optBoolean("isNotificationEnabled", true),
                    isEmergencyVolunteer = obj.optBoolean("isEmergencyVolunteer", true),
                    role = obj.optString("role", "user"),
                    registeredAt = obj.optLong("registeredAt", System.currentTimeMillis())
                )
                _userProfile.value = cachedProfile
                _isUserLoggedIn.value = true
                prefs.edit().putBoolean("is_logged_in", true).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
                saveProfileToPrefs()
                loadAppointmentsFromPrefs(cachedProfile.id)
                firebaseService.saveUserProfile(cachedProfile)
                attachCloudListeners()
                onSuccess(cachedProfile)
                return
            } catch (e: Exception) {
                Log.w("BloodSyncRepository", "Notice reading cached donor profile: ${e.message}")
            }
        }

        // 3. Check local donors directory
        val localDonor = _donors.firstOrNull {
            it.email.trim().equals(cleanEmail, ignoreCase = true)
        }
        if (localDonor != null) {
            val updated = if (!firebaseUid.isNullOrBlank()) localDonor.copy(id = firebaseUid) else localDonor
            _userProfile.value = updated
            _isUserLoggedIn.value = true
            prefs.edit().putBoolean("is_logged_in", true).apply()
            fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
            saveProfileToPrefs()
            loadAppointmentsFromPrefs(updated.id)
            attachCloudListeners()
            onSuccess(updated)
            return
        }

        // 4. Search Firebase Firestore Cloud database & Firebase Auth for registered donor record
        firebaseService.findRegisteredDonor(cleanEmail, firebaseUid) { cloudProfile ->
            if (cloudProfile != null || hasExistingAuthAccount) {
                // Verified in Firebase Cloud or Firebase Auth: this is an EXISTING REGISTERED DONOR / USER!
                val base = cloudProfile ?: UserProfile(
                    id = firebaseUid ?: ("usr_" + cleanEmail.hashCode()),
                    name = if (displayName.isNotBlank() && displayName != "Google User") displayName else cleanEmail.substringBefore("@").replace(".", " "),
                    email = cleanEmail,
                    role = "user",
                    registeredAt = System.currentTimeMillis()
                )
                val finalProfile = if (!firebaseUid.isNullOrBlank()) base.copy(id = firebaseUid) else base
                _userProfile.value = finalProfile
                _isUserLoggedIn.value = true
                prefs.edit().putBoolean("is_logged_in", true).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
                saveProfileToPrefs()
                loadAppointmentsFromPrefs(finalProfile.id)
                firebaseService.saveUserProfile(finalProfile)
                attachCloudListeners()
                onSuccess(finalProfile)
            } else {
                // NOT in Firebase Firestore, NOT in Firebase Auth, NOT in local cache:
                // This is a NEW GMAIL / UNREGISTERED USER!
                // Strictly block entry, sign out temporary auth session, and notify user
                try {
                    firebaseService.getFirebaseAuth()?.signOut()
                } catch (_: Exception) {}
                _isUserLoggedIn.value = false
                prefs.edit().putBoolean("is_logged_in", false).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", false).apply()
                onNotRegistered()
            }
        }
    }

    fun loginWithExistingGoogleAccount(profile: UserProfile) {
        _userProfile.value = profile
        _isUserLoggedIn.value = true
        prefs.edit().putBoolean("is_logged_in", true).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
        saveProfileToPrefs()
        firebaseService.saveUserProfile(profile)
        loadAppointmentsFromPrefs(profile.id)
        attachCloudListeners()
    }

    @Deprecated("Use verifyAndLoginGoogleDonor to ensure only registered donors enter the app")
    fun loginWithGoogleAccount(displayName: String, email: String) {
        verifyAndLoginGoogleDonor(
            displayName = displayName,
            email = email,
            firebaseUid = null,
            onSuccess = {},
            onNotRegistered = {},
            onError = {}
        )
    }

    fun registerBloodBankInstitution(
        bankName: String,
        licenseNumber: String,
        email: String,
        phone: String,
        city: String,
        address: String
    ) {
        val now = System.currentTimeMillis()
        val bankId = "bb_" + UUID.randomUUID().toString().take(8)
        val bloodBank = BloodBank(
            id = bankId,
            name = bankName.ifBlank { "Blood Bank" },
            address = if (address.isNotBlank()) "$address, $city (Lic: $licenseNumber)" else "$city (Lic: $licenseNumber)",
            distanceKm = 0.0,
            phone = phone.ifBlank { "+91 98765 43210" },
            bloodStockStatus = "Institution Verified",
            openHours = "24/7 Operations"
        )
        addBloodBank(bloodBank)

        val profile = UserProfile(
            id = bankId,
            name = bankName.ifBlank { "Blood Bank Organization" },
            email = email,
            phone = phone,
            bloodGroup = "All Types (Blood Bank)",
            city = city.ifBlank { "National Network" },
            address = address,
            isAvailableDonor = false,
            role = "blood_bank",
            licenseNumber = licenseNumber.trim(),
            registeredAt = now
        )

        // Clean slate for newly registered blood bank: wipe past notifications, appointments, emergency requests
        _notifications.clear()
        _unreadNotificationCount.intValue = 0
        _appointments.clear()
        _emergencyRequests.clear()
        _donationHistory.clear()
        _certificates.clear()

        prefs.edit()
            .putBoolean("is_logged_in", true)
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_$bankId", now)
            .apply()

        fallbackPrefs.edit()
            .putBoolean("is_logged_in", true)
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .putLong("registered_at", now)
            .putLong("registered_at_$bankId", now)
            .apply()

        if (licenseNumber.isNotBlank()) {
            prefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
            fallbackPrefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
        }

        com.bloodsync.data.emergency.EmergencyAlertManager.reset(context)

        _userProfile.value = profile
        _isUserLoggedIn.value = true
        saveProfileToPrefs()
        firebaseService.saveUserProfile(profile)
        attachCloudListeners()
    }

    fun loginBloodBankInstitution(
        email: String,
        bankName: String? = null
    ) {
        val existing = _bloodBanks.firstOrNull { it.phone.contains(email, ignoreCase = true) }
            ?: _bloodBanks.firstOrNull()
        val name = bankName ?: existing?.name ?: _userProfile.value.name.takeIf { it.isNotBlank() } ?: "Blood Bank Workspace"
        val existingLic = _userProfile.value.licenseNumber.takeIf { it.isNotBlank() }
            ?: getEffectiveLicenseNumber()
        val profile = _userProfile.value.copy(
            id = existing?.id ?: _userProfile.value.id.takeIf { it.isNotBlank() } ?: ("bb_" + UUID.randomUUID().toString().take(8)),
            name = name,
            email = email,
            phone = existing?.phone ?: _userProfile.value.phone.ifBlank { "+91 98250 12345" },
            bloodGroup = "All Types (Blood Bank)",
            city = _userProfile.value.city.takeIf { it.isNotBlank() && it != "National Network" } ?: "Registered Institution",
            address = existing?.address ?: _userProfile.value.address,
            isAvailableDonor = false,
            role = "blood_bank",
            licenseNumber = existingLic
        )
        _userProfile.value = profile
        _isUserLoggedIn.value = true
        prefs.edit().putBoolean("is_logged_in", true).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
        if (existingLic.isNotBlank()) {
            prefs.edit().putString("saved_license_number", existingLic).apply()
            fallbackPrefs.edit().putString("saved_license_number", existingLic).apply()
        }
        saveProfileToPrefs()
        loadAppointmentsFromPrefs(profile.id)
        attachCloudListeners()
    }

    /**
     * Authenticates Blood Bank with Firebase Auth using email and password, preventing unverified password bypass.
     */
    fun signInBloodBankWithEmailAndPassword(
        email: String,
        pass: String,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val auth = firebaseService.getFirebaseAuth()
        if (auth != null) {
            try {
                val cleanEmail = email.trim()
                val cleanPass = pass.trim()
                if (cleanEmail.isBlank() || !ValidationHelper.isValidGmail(cleanEmail)) {
                    onFailure("Invalid email format! Only @gmail.com is allowed (e.g. name@gmail.com).")
                    return
                }
                if (cleanPass.length < 6) {
                    onFailure("Password must be at least 6 characters.")
                    return
                }

                auth.signInWithEmailAndPassword(cleanEmail, cleanPass)
                    .addOnSuccessListener { authResult ->
                        val user = authResult.user
                        if (user != null && !user.isEmailVerified) {
                            auth.signOut()
                            onFailure("Please verify your email before logging in. A verification link was sent to your email.")
                            return@addOnSuccessListener
                        }
                        val uid = user?.uid ?: ""
                        // Fetch or set blood bank profile locally
                        loginBloodBankInstitution(email = cleanEmail, bankName = null)
                        if (uid.isNotBlank()) {
                            firebaseService.removeFromPublicDonorsDirectory(uid)
                        }
                        firebaseService.fetchUserProfile(uid) { cloudProfile ->
                            if (cloudProfile != null) {
                                val mergedLic = cloudProfile.licenseNumber.ifBlank { getEffectiveLicenseNumber() }
                                _userProfile.value = cloudProfile.copy(
                                    role = "blood_bank",
                                    isAvailableDonor = false,
                                    licenseNumber = mergedLic
                                )
                                saveProfileToPrefs()
                            }
                        }
                        onSuccess()
                    }
                    .addOnFailureListener { e ->
                        val userFriendlyError = when (e) {
                            is com.google.firebase.auth.FirebaseAuthInvalidUserException -> "Account not found or deleted. Please register."
                            is com.google.firebase.auth.FirebaseAuthInvalidCredentialsException -> "Incorrect password."
                            is com.google.firebase.FirebaseNetworkException -> "Network error. Please check your internet connection."
                            else -> e.localizedMessage ?: "Authentication failed. Please check credentials."
                        }
                        onFailure(userFriendlyError)
                    }
            } catch (e: Throwable) {
                Log.e("BloodSyncAuth", "Unexpected error in signInBloodBankWithEmailAndPassword", e)
                onFailure(e.localizedMessage ?: "Failed to sign in. Please check your email and password.")
            }
        } else {
            onFailure("Firebase Authentication service is initializing. Please try again.")
        }
    }

    /**
     * Registers a new Blood Bank account with Firebase Auth credentials.
     */
    fun registerBloodBankWithCredentials(
        bankName: String,
        licenseNumber: String,
        email: String,
        phone: String,
        city: String,
        address: String,
        pass: String,
        onVerificationSent: (String) -> Unit,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val auth = firebaseService.getFirebaseAuth()
        if (auth != null && email.isNotBlank()) {
            try {
                auth.createUserWithEmailAndPassword(email, pass)
                    .addOnSuccessListener { authResult ->
                        val user = authResult.user
                        val uid = user?.uid ?: ""
                        
                        // Set displayName
                        val profileUpdates = com.google.firebase.auth.userProfileChangeRequest {
                            displayName = bankName
                        }
                        user?.updateProfile(profileUpdates)

                        user?.sendEmailVerification()?.addOnCompleteListener { verificationTask ->
                            if (verificationTask.isSuccessful) {
                                val now = System.currentTimeMillis()
                                val bankId = uid.ifBlank { "bb_" + UUID.randomUUID().toString().take(8) }
                                val bloodBank = BloodBank(
                                    id = bankId,
                                    name = bankName.ifBlank { "Blood Bank" },
                                    address = if (address.isNotBlank()) "$address, $city (Lic: $licenseNumber)" else "$city (Lic: $licenseNumber)",
                                    distanceKm = 0.0,
                                    phone = phone.ifBlank { "+91 98765 43210" },
                                    bloodStockStatus = "Institution Verified",
                                    openHours = "24/7 Operations"
                                )
                                addBloodBank(bloodBank)

                                val profile = UserProfile(
                                    id = bankId,
                                    name = bankName,
                                    email = email,
                                    phone = phone,
                                    bloodGroup = "All Types (Blood Bank)",
                                    city = city,
                                    address = address,
                                    isAvailableDonor = false,
                                    role = "blood_bank",
                                    licenseNumber = licenseNumber.trim(),
                                    registeredAt = now
                                )

                                // Clean slate for new registered blood bank
                                _notifications.clear()
                                _unreadNotificationCount.intValue = 0
                                _appointments.clear()
                                _emergencyRequests.clear()
                                _donationHistory.clear()
                                _certificates.clear()

                                prefs.edit()
                                    .remove("notifications_json")
                                    .remove("appointments_json")
                                    .remove("emergency_json")
                                    .remove("donation_history_json")
                                    .remove("certificates_json")
                                    .putLong("registered_at", now)
                                    .putLong("registered_at_$bankId", now)
                                    .apply()

                                fallbackPrefs.edit()
                                    .remove("notifications_json")
                                    .remove("appointments_json")
                                    .remove("emergency_json")
                                    .remove("donation_history_json")
                                    .remove("certificates_json")
                                    .putLong("registered_at", now)
                                    .putLong("registered_at_$bankId", now)
                                    .apply()

                                com.bloodsync.data.emergency.EmergencyAlertManager.reset(context)

                                _userProfile.value = profile
                                if (licenseNumber.isNotBlank()) {
                                    prefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
                                    fallbackPrefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
                                }
                                saveProfileToPrefs()
                                firebaseService.saveUserProfile(profile)

                                auth.signOut()
                                onVerificationSent("Registration successful! A verification email has been sent to $email. Please verify your email before signing in.")
                            } else {
                                onFailure("Failed to send verification email: " + (verificationTask.exception?.localizedMessage ?: ""))
                            }
                        }
                    }
                    .addOnFailureListener { e ->
                        val userFriendlyError = when (e) {
                            is com.google.firebase.auth.FirebaseAuthUserCollisionException -> "This email is already registered. Try signing in instead."
                            is com.google.firebase.auth.FirebaseAuthWeakPasswordException -> "Password is too weak. Please use at least 6 characters."
                            is com.google.firebase.FirebaseNetworkException -> "Network error. Please check your internet connection."
                            else -> e.localizedMessage ?: "Registration failed."
                        }
                        onFailure(userFriendlyError)
                    }
            } catch (e: Throwable) {
                Log.e("BloodSyncAuth", "Unexpected error in registerBloodBankWithCredentials", e)
                onFailure(e.localizedMessage ?: "Failed to register. Please check your details.")
            }
        } else {
            onFailure("Firebase Auth not initialized or invalid email.")
        }
    }

    fun setLoggedIn(loggedIn: Boolean) {
        _isUserLoggedIn.value = loggedIn
        prefs.edit().putBoolean("is_logged_in", loggedIn).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", loggedIn).apply()
        if (loggedIn) {
            attachCloudListeners()
        }
    }

    fun logoutUser() {
        val currentP = _userProfile.value
        val cleanEmail = currentP.email.trim().lowercase()
        if (cleanEmail.isNotBlank()) {
            val profileJson = prefs.getString("user_profile_json", null) ?: fallbackPrefs.getString("user_profile_json", null)
            if (profileJson != null) {
                prefs.edit()
                    .putString("registered_donor_$cleanEmail", profileJson)
                    .putString("last_known_donor_profile", profileJson)
                    .apply()
                fallbackPrefs.edit()
                    .putString("registered_donor_$cleanEmail", profileJson)
                    .putString("last_known_donor_profile", profileJson)
                    .apply()
            }
        }
        _isUserLoggedIn.value = false
        val uid = _userProfile.value.id
        prefs.edit()
            .putBoolean("is_logged_in", false)
            .remove("user_profile_json")
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .remove("registered_at")
            .remove("registered_at_$uid")
            .apply()
        fallbackPrefs.edit()
            .putBoolean("is_logged_in", false)
            .remove("user_profile_json")
            .remove("notifications_json")
            .remove("appointments_json")
            .remove("emergency_json")
            .remove("donation_history_json")
            .remove("certificates_json")
            .remove("registered_at")
            .remove("registered_at_$uid")
            .apply()
        detachCloudListeners()
        try {
            firebaseService.getFirebaseAuth()?.signOut()
        } catch (_: Exception) {}
        _userProfile.value = UserProfile()
        _healthRecord.value = HealthRecord()
        _appointments.clear()
        _certificates.clear()
        _donationHistory.clear()
        _emergencyRequests.clear()
        _notifications.clear()
        _unreadNotificationCount.intValue = 0
        com.bloodsync.data.emergency.EmergencyAlertManager.reset(context)
    }

    /**
     * Send password reset email via Firebase Auth.
     */
    fun sendPasswordResetEmail(
        email: String,
        onSuccess: () -> Unit,
        onFailure: (String) -> Unit
    ) {
        val auth = firebaseService.getFirebaseAuth()
        if (auth != null) {
            val cleanEmail = email.trim().lowercase()
            if (cleanEmail.isBlank() || !ValidationHelper.isValidGmail(cleanEmail)) {
                onFailure("Invalid email format! Only @gmail.com is allowed (e.g. name@gmail.com).")
                return
            }
            try {
                auth.sendPasswordResetEmail(cleanEmail)
                    .addOnSuccessListener {
                        Log.d("BloodSyncAuth", "Password reset email dispatch requested for: $cleanEmail")
                        onSuccess()
                    }
                    .addOnFailureListener { e ->
                        val userFriendlyError = when {
                            e.message?.contains("user-not-found", ignoreCase = true) == true -> "No account found with this email."
                            e.message?.contains("network", ignoreCase = true) == true -> "Network connection error. Please check your internet."
                            else -> e.localizedMessage ?: "Failed to send reset email."
                        }
                        onFailure(userFriendlyError)
                    }
            } catch (e: Throwable) {
                onFailure(e.localizedMessage ?: "Failed to send password reset email.")
            }
        } else {
            onFailure("Firebase Authentication service is initializing. Please try again.")
        }
    }

    /**
     * Attaches or re-attaches real-time Firebase Firestore snapshot listeners.
     */
    fun attachCloudListeners() {
        setupFirebaseSync()
    }

    /**
     * Detaches all active Firebase Cloud listeners to prevent memory & read quota leaks.
     */
    fun detachCloudListeners() {
        try {
            firebaseService.cleanup()
            Log.d("BloodSyncRepository", "All Firebase Cloud listeners detached cleanly.")
        } catch (e: Exception) {
            Log.w("BloodSyncRepository", "Notice during listener detachment: ${e.message}")
        }
    }

    // ==========================================
    // LOCAL PERSISTENCE (SharedPreferences)
    // ==========================================
    fun saveAllToPrefs() {
        saveProfileToPrefs()
        saveHealthToPrefs()
        saveCertificatesToPrefs()
        saveHistoryToPrefs()
        saveAppointmentsToPrefs()
        saveEmergencyToPrefs()
        saveNotificationsToPrefs()
    }

    private fun saveProfileToPrefs() {
        val p = _userProfile.value
        val obj = JSONObject().apply {
            put("id", p.id)
            put("name", p.name)
            put("email", p.email)
            put("phone", p.phone)
            put("bloodGroup", p.bloodGroup)
            put("city", p.city)
            put("address", p.address)
            put("gender", p.gender)
            put("dob", p.dob)
            put("age", p.age)
            put("totalDonations", p.totalDonations)
            put("livesSaved", p.livesSaved)
            put("isAvailableDonor", p.isAvailableDonor)
            put("isNotificationEnabled", p.isNotificationEnabled)
            put("isEmergencyVolunteer", p.isEmergencyVolunteer)
            put("role", p.role)
            put("licenseNumber", p.licenseNumber)
            put("registeredAt", p.registeredAt)
            if (p.latitude != null) put("latitude", p.latitude)
            if (p.longitude != null) put("longitude", p.longitude)
        }
        prefs.edit().putString("user_profile_json", obj.toString()).apply()
        fallbackPrefs.edit().putString("user_profile_json", obj.toString()).apply()
        if (p.licenseNumber.isNotBlank()) {
            prefs.edit().putString("saved_license_number", p.licenseNumber).apply()
            fallbackPrefs.edit().putString("saved_license_number", p.licenseNumber).apply()
        }

        val cleanEmail = p.email.trim().lowercase()
        if (cleanEmail.isNotBlank()) {
            prefs.edit()
                .putString("registered_donor_$cleanEmail", obj.toString())
                .putString("last_known_donor_profile", obj.toString())
                .apply()
            fallbackPrefs.edit()
                .putString("registered_donor_$cleanEmail", obj.toString())
                .putString("last_known_donor_profile", obj.toString())
                .apply()
        }
    }

    private fun saveHealthToPrefs() {
        val h = _healthRecord.value
        val obj = JSONObject().apply {
            put("age", h.age)
            put("gender", h.gender)
            put("weightKg", h.weightKg)
            put("lastDonationDateString", h.lastDonationDateString)
            put("hemoglobinGPerDl", h.hemoglobinGPerDl)
            put("systolicBp", h.systolicBp)
            put("diastolicBp", h.diastolicBp)
            put("pulseBpm", h.pulseBpm)
            put("hasTattooRecent", h.hasTattooRecent)
            put("hasColdFeverRecent", h.hasColdFeverRecent)
            put("hasAntibioticsRecent", h.hasAntibioticsRecent)
            put("isPregnant", h.isPregnant)
        }
        prefs.edit().putString("health_record_json", obj.toString()).apply()
    }

    private fun saveCertificatesToPrefs() {
        val array = JSONArray()
        for (c in _certificates) {
            val obj = JSONObject().apply {
                put("id", c.id)
                put("certificateCode", c.certificateCode)
                put("donorName", c.donorName)
                put("bloodGroup", c.bloodGroup)
                put("donationDate", c.donationDate)
                put("donationCount", c.donationCount)
                put("donationMilestone", c.donationMilestone)
                put("hospitalName", c.hospitalName)
                put("units", c.units)
                put("verifiedBy", c.verifiedBy)
                put("issueDate", c.issueDate)
                put("qrVerificationCode", c.qrVerificationCode)
            }
            array.put(obj)
        }
        prefs.edit().putString("certificates_json", array.toString()).apply()
    }

    private fun saveHistoryToPrefs() {
        val array = JSONArray()
        for (r in _donationHistory) {
            val obj = JSONObject().apply {
                put("id", r.id)
                put("date", r.date)
                put("hospitalName", r.hospitalName)
                put("location", r.location)
                put("bloodGroup", r.bloodGroup)
                put("unitsDonated", r.unitsDonated)
                put("donationType", r.donationType)
                put("status", r.status.name)
                put("certificateId", r.certificateId ?: "")
                put("hemoglobinRecorded", r.hemoglobinRecorded)
                put("bloodPressure", r.bloodPressure)
                put("pulseRate", r.pulseRate)
                put("doctorOrPhlebotomist", r.doctorOrPhlebotomist)
                put("notes", r.notes)
            }
            array.put(obj)
        }
        prefs.edit().putString("donation_history_json", array.toString()).apply()
    }

    private fun saveAppointmentsToPrefs() {
        val array = JSONArray()
        for (a in _appointments) {
            val obj = JSONObject().apply {
                put("id", a.id)
                put("bloodBankId", a.bloodBankId)
                put("bloodBankName", a.bloodBankName)
                put("bloodBankAddress", a.bloodBankAddress)
                put("date", a.date)
                put("timeSlot", a.timeSlot)
                put("donationType", a.donationType)
                put("status", a.status.name)
                put("referenceCode", a.referenceCode)
                put("reminderEnabled", a.reminderEnabled)
                put("bookedAt", a.bookedAt)
                put("userId", a.userId)
                put("donorName", a.donorName)
                put("donorPhone", a.donorPhone)
                put("donorBloodGroup", a.donorBloodGroup)
                put("createdAtMillis", a.createdAtMillis)
            }
            array.put(obj)
        }
        prefs.edit().putString("appointments_json", array.toString()).apply()
        fallbackPrefs.edit().putString("appointments_json", array.toString()).apply()
    }

    fun loadAppointmentsFromPrefs(targetId: String = "") {
        val jsonStr = prefs.getString("appointments_json", null) ?: fallbackPrefs.getString("appointments_json", null)
        val effectiveTargetId = targetId.ifBlank { _userProfile.value.id }
        val userPhone = _userProfile.value.phone.replace("+91", "").replace(" ", "").trim()
        val isBank = _userProfile.value.role == "blood_bank"
        val bankName = _userProfile.value.name.trim()

        val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
            ?: prefs.getLong("registered_at_${effectiveTargetId}", 0L).takeIf { it > 0L }
            ?: fallbackPrefs.getLong("registered_at_${effectiveTargetId}", 0L).takeIf { it > 0L }
            ?: prefs.getLong("registered_at", 0L).takeIf { it > 0L }
            ?: fallbackPrefs.getLong("registered_at", 0L)

        _appointments.clear()
        if (effectiveTargetId.isBlank() && userPhone.isBlank()) {
            return
        }

        jsonStr?.let {
            val array = JSONArray(it)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val aptBankId = obj.getString("bloodBankId")
                val aptBankName = obj.getString("bloodBankName")
                val aptUserId = obj.optString("userId", "")
                val aptDonorPhone = obj.optString("donorPhone", "").replace("+91", "").replace(" ", "").trim()
                val aptCreatedAt = obj.optLong("createdAtMillis", 0L)

                if (registeredAt > 0L) {
                    if (aptCreatedAt in 1 until registeredAt) continue
                    if (aptCreatedAt == 0L) continue
                }

                val matches = if (isBank) {
                    effectiveTargetId.isNotBlank() && (aptBankId == effectiveTargetId || (bankName.isNotBlank() && aptBankName.equals(bankName, ignoreCase = true)))
                } else {
                    (effectiveTargetId.isNotBlank() && aptUserId == effectiveTargetId) ||
                    (userPhone.isNotBlank() && aptDonorPhone.isNotBlank() && userPhone.takeLast(10) == aptDonorPhone.takeLast(10))
                }

                if (matches) {
                    _appointments.add(
                        Appointment(
                            id = obj.getString("id"),
                            bloodBankId = aptBankId,
                            bloodBankName = aptBankName,
                            bloodBankAddress = obj.getString("bloodBankAddress"),
                            date = obj.getString("date"),
                            timeSlot = obj.getString("timeSlot"),
                            donationType = obj.optString("donationType", "Whole Blood"),
                            status = AppointmentStatus.valueOf(obj.optString("status", "UPCOMING")),
                            referenceCode = obj.getString("referenceCode"),
                            reminderEnabled = obj.optBoolean("reminderEnabled", true),
                            bookedAt = obj.optString("bookedAt", ""),
                            userId = aptUserId,
                            donorName = obj.optString("donorName", ""),
                            donorPhone = obj.optString("donorPhone", ""),
                            donorBloodGroup = obj.optString("donorBloodGroup", ""),
                            createdAtMillis = aptCreatedAt
                        )
                    )
                }
            }
        }
    }

    private fun saveEmergencyToPrefs() {
        val array = JSONArray()
        for (e in _emergencyRequests) {
            val obj = JSONObject().apply {
                put("id", e.id)
                put("patientName", e.patientName)
                put("bloodGroupNeeded", e.bloodGroupNeeded)
                put("unitsRequired", e.unitsRequired)
                put("hospitalName", e.hospitalName)
                put("hospitalAddress", e.hospitalAddress)
                put("contactPhone", e.contactPhone)
                put("urgencyLevel", e.urgencyLevel.name)
                put("additionalNotes", e.additionalNotes)
                put("requestedAt", e.requestedAt)
                put("status", e.status.name)
                put("donorsNotifiedCount", e.donorsNotifiedCount)
                put("requesterId", e.requesterId)
                put("createdAtMillis", e.createdAtMillis)
                if (e.latitude != null) put("latitude", e.latitude)
                if (e.longitude != null) put("longitude", e.longitude)
            }
            array.put(obj)
        }
        prefs.edit().putString("emergency_json", array.toString()).apply()
        fallbackPrefs.edit().putString("emergency_json", array.toString()).apply()
    }

    private fun saveNotificationsToPrefs() {
        val array = JSONArray()
        for (n in _notifications) {
            val obj = JSONObject().apply {
                put("id", n.id)
                put("title", n.title)
                put("message", n.message)
                put("timestamp", n.timestamp)
                put("type", n.type.name)
                put("isRead", n.isRead)
                put("targetScreen", n.targetScreen ?: "")
                put("targetId", n.targetId ?: "")
                put("recipientId", n.recipientId)
                put("createdAtMillis", n.createdAtMillis)
            }
            array.put(obj)
        }
        prefs.edit().putString("notifications_json", array.toString()).apply()
        fallbackPrefs.edit().putString("notifications_json", array.toString()).apply()
    }

    private fun loadFromPrefs() {
        try {
            val firebaseUser = firebaseService.getFirebaseAuth()?.currentUser
            val isFirebaseUserLoggedIn = firebaseUser != null && !firebaseUser.isAnonymous
            val isPrefsLoggedIn = prefs.getBoolean("is_logged_in", false) || fallbackPrefs.getBoolean("is_logged_in", false)

            // Profile
            val profileJsonStr = prefs.getString("user_profile_json", null) ?: fallbackPrefs.getString("user_profile_json", null)
            profileJsonStr?.let {
                val obj = JSONObject(it)
                val rawLic = obj.optString("licenseNumber", "")
                val fallbackLic = rawLic.ifBlank {
                    extractLicenseFromAddress(obj.optString("address", ""))
                        ?: prefs.getString("saved_license_number", "")
                        ?: fallbackPrefs.getString("saved_license_number", "")
                        ?: ""
                }
                _userProfile.value = UserProfile(
                    id = obj.optString("id", if (isFirebaseUserLoggedIn) firebaseUser?.uid ?: "" else ""),
                    name = obj.optString("name", if (isFirebaseUserLoggedIn) firebaseUser?.displayName ?: "" else ""),
                    email = obj.optString("email", if (isFirebaseUserLoggedIn) firebaseUser?.email ?: "" else ""),
                    phone = obj.optString("phone", ""),
                    bloodGroup = obj.optString("bloodGroup", ""),
                    city = obj.optString("city", ""),
                    address = obj.optString("address", ""),
                    gender = obj.optString("gender", ""),
                    dob = obj.optString("dob", ""),
                    age = obj.optInt("age", 0),
                    totalDonations = obj.optInt("totalDonations", 0),
                    livesSaved = obj.optInt("livesSaved", 0),
                    isAvailableDonor = obj.optBoolean("isAvailableDonor", true),
                    isNotificationEnabled = obj.optBoolean("isNotificationEnabled", true),
                    isEmergencyVolunteer = obj.optBoolean("isEmergencyVolunteer", true),
                    role = obj.optString("role", "user"),
                    licenseNumber = fallbackLic,
                    registeredAt = obj.optLong("registeredAt", prefs.getLong("registered_at", 0L)),
                    latitude = if (obj.has("latitude") && !obj.isNull("latitude")) obj.getDouble("latitude") else null,
                    longitude = if (obj.has("longitude") && !obj.isNull("longitude")) obj.getDouble("longitude") else null
                )
            }

            // Purge dummy/incomplete sessions to prevent auto-filling fake data
            val currentP = _userProfile.value
            val isComplete = if (currentP.role == "blood_bank") {
                currentP.licenseNumber.isNotBlank() || currentP.name.isNotBlank()
            } else {
                currentP.bloodGroup.isNotBlank() && currentP.phone.isNotBlank() && currentP.name != "Google Donor"
            }

            val isLoggedIn = isPrefsLoggedIn && isComplete && (firebaseUser == null || isFirebaseUserLoggedIn)
            _isUserLoggedIn.value = isLoggedIn

            if (isLoggedIn) {
                prefs.edit().putBoolean("is_logged_in", true).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
            } else {
                prefs.edit().putBoolean("is_logged_in", false).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", false).apply()
            }

            // If Firebase user is authenticated but local profile is missing, restore ONLY if cloud has full registered details
            if (isFirebaseUserLoggedIn && (_userProfile.value.id.isBlank() || _userProfile.value.email.isBlank())) {
                val cleanEmail = firebaseUser?.email ?: ""
                firebaseService.fetchUserProfile(firebaseUser?.uid ?: "") { cloudProfile ->
                    if (cloudProfile != null && cloudProfile.bloodGroup.isNotBlank() && cloudProfile.phone.isNotBlank()) {
                        _userProfile.value = cloudProfile
                        saveProfileToPrefs()
                    }
                }
            }

            // Health
            prefs.getString("health_record_json", null)?.let {
                val obj = JSONObject(it)
                _healthRecord.value = HealthRecord(
                    age = obj.optInt("age", 26),
                    gender = obj.optString("gender", "Male"),
                    weightKg = obj.optDouble("weightKg", 68.0),
                    lastDonationDateString = obj.optString("lastDonationDateString", ""),
                    hemoglobinGPerDl = obj.optDouble("hemoglobinGPerDl", 14.2),
                    systolicBp = obj.optInt("systolicBp", 120),
                    diastolicBp = obj.optInt("diastolicBp", 80),
                    pulseBpm = obj.optInt("pulseBpm", 72),
                    hasTattooRecent = obj.optBoolean("hasTattooRecent", false),
                    hasColdFeverRecent = obj.optBoolean("hasColdFeverRecent", false),
                    hasAntibioticsRecent = obj.optBoolean("hasAntibioticsRecent", false),
                    isPregnant = obj.optBoolean("isPregnant", false)
                )
            }

            // Certificates
            prefs.getString("certificates_json", null)?.let {
                val array = JSONArray(it)
                _certificates.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    _certificates.add(
                        Certificate(
                            id = obj.getString("id"),
                            certificateCode = obj.getString("certificateCode"),
                            donorName = obj.getString("donorName"),
                            bloodGroup = obj.getString("bloodGroup"),
                            donationDate = obj.getString("donationDate"),
                            donationCount = obj.getInt("donationCount"),
                            donationMilestone = obj.getString("donationMilestone"),
                            hospitalName = obj.getString("hospitalName"),
                            units = obj.optInt("units", 1),
                            verifiedBy = obj.getString("verifiedBy"),
                            issueDate = obj.getString("issueDate"),
                            qrVerificationCode = obj.getString("qrVerificationCode")
                        )
                    )
                }
            }

            // History
            prefs.getString("donation_history_json", null)?.let {
                val array = JSONArray(it)
                _donationHistory.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    _donationHistory.add(
                        DonationRecord(
                            id = obj.getString("id"),
                            date = obj.getString("date"),
                            hospitalName = obj.getString("hospitalName"),
                            location = obj.getString("location"),
                            bloodGroup = obj.getString("bloodGroup"),
                            unitsDonated = obj.optInt("unitsDonated", 1),
                            donationType = obj.optString("donationType", "Whole Blood"),
                            status = DonationStatus.valueOf(obj.optString("status", "VERIFIED")),
                            certificateId = obj.optString("certificateId").takeIf { s -> s.isNotEmpty() },
                            hemoglobinRecorded = obj.optDouble("hemoglobinRecorded", 14.0),
                            bloodPressure = obj.optString("bloodPressure", "120/80 mmHg"),
                            pulseRate = obj.optInt("pulseRate", 72),
                            doctorOrPhlebotomist = obj.optString("doctorOrPhlebotomist", "Medical Officer"),
                            notes = obj.optString("notes", "")
                        )
                    )
                }
            }

            // Appointments
            loadAppointmentsFromPrefs()

            // Emergency
            val emgJson = prefs.getString("emergency_json", null) ?: fallbackPrefs.getString("emergency_json", null)
            emgJson?.let {
                val array = JSONArray(it)
                _emergencyRequests.clear()
                val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
                    ?: prefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
                    ?: prefs.getLong("registered_at", 0L)

                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val patient = obj.optString("patientName", "")
                    val hospital = obj.optString("hospitalName", "")
                    val emgId = obj.optString("id", "")
                    val reqCreated = obj.optLong("createdAtMillis", 0L)
                    val reqTime = obj.optString("requestedAt", "").toLongOrNull() ?: reqCreated

                    if (patient.contains("Jane Doe", ignoreCase = true) ||
                        hospital.contains("Metro General", ignoreCase = true) ||
                        patient.equals("any one", ignoreCase = true) ||
                        hospital.equals("no one", ignoreCase = true) ||
                        emgId.startsWith("emg_dummy")
                    ) {
                        continue
                    }
                    if (registeredAt > 0L && reqTime > 0L && reqTime < registeredAt) {
                        continue
                    }
                    _emergencyRequests.add(
                        EmergencyRequest(
                            id = emgId,
                            patientName = patient,
                            bloodGroupNeeded = obj.getString("bloodGroupNeeded"),
                            unitsRequired = obj.getInt("unitsRequired"),
                            hospitalName = hospital,
                            hospitalAddress = obj.getString("hospitalAddress"),
                            contactPhone = obj.getString("contactPhone"),
                            urgencyLevel = UrgencyLevel.valueOf(obj.optString("urgencyLevel", "IMMEDIATE")),
                            additionalNotes = obj.optString("additionalNotes", ""),
                            requestedAt = obj.optString("requestedAt", "Recent"),
                            status = EmergencyStatus.valueOf(obj.optString("status", "BROADCASTING")),
                            donorsNotifiedCount = obj.optInt("donorsNotifiedCount", 1),
                            responders = emptyList(),
                            latitude = if (obj.has("latitude") && !obj.isNull("latitude")) obj.getDouble("latitude") else null,
                            longitude = if (obj.has("longitude") && !obj.isNull("longitude")) obj.getDouble("longitude") else null,
                            requesterId = obj.optString("requesterId", ""),
                            createdAtMillis = reqCreated
                        )
                    )
                }
            }

            // Notifications
            val notifsJson = prefs.getString("notifications_json", null) ?: fallbackPrefs.getString("notifications_json", null)
            _notifications.clear()
            val currentUid = _userProfile.value.id
            val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
                ?: prefs.getLong("registered_at_${currentUid}", 0L).takeIf { it > 0L }
                ?: prefs.getLong("registered_at", 0L)

            if (_isUserLoggedIn.value && currentUid.isNotBlank()) {
                notifsJson?.let {
                    val array = JSONArray(it)
                    for (i in 0 until array.length()) {
                        val obj = array.getJSONObject(i)
                        val title = obj.getString("title")
                        val notifRecipient = obj.optString("recipientId", "")
                        val notifCreated = obj.optLong("createdAtMillis", 0L)

                        if (notifRecipient.isNotBlank() && notifRecipient != currentUid) {
                            continue
                        }
                        if (registeredAt > 0L && notifCreated > 0L && notifCreated < registeredAt) {
                            continue
                        }

                        // Filter out legacy login/portal connection/new donor notifications and emergency broadcasts for users
                        if (title.contains("Blood Bank Portal Connected", ignoreCase = true) ||
                            title.contains("Blood Bank Sign-In", ignoreCase = true) ||
                            title.contains("New Donor Registered!", ignoreCase = true) ||
                            (_userProfile.value.role != "blood_bank" && (obj.optString("type", "") == "EMERGENCY" || title.contains("Blood Needed", ignoreCase = true)))
                        ) {
                            continue
                        }
                        _notifications.add(
                            AppNotification(
                                id = obj.getString("id"),
                                title = obj.getString("title"),
                                message = obj.getString("message"),
                                timestamp = obj.getString("timestamp"),
                                type = NotificationType.valueOf(obj.optString("type", "SYSTEM")),
                                isRead = obj.optBoolean("isRead", false),
                                targetScreen = obj.optString("targetScreen").takeIf { s -> s.isNotEmpty() },
                                targetId = obj.optString("targetId").takeIf { s -> s.isNotEmpty() },
                                recipientId = notifRecipient,
                                createdAtMillis = notifCreated
                            )
                        )
                    }
                }
            }
            updateUnreadCount()

            // Blood Bank Inventory Stock
            prefs.getString("blood_stock_json", null)?.let {
                val obj = JSONObject(it)
                _bloodStock.clear()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    _bloodStock[key] = obj.getInt(key)
                }
            }
            // Blood Banks
            prefs.getString("blood_banks_json", null)?.let {
                val array = JSONArray(it)
                _bloodBanks.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val id = obj.getString("id")
                    val name = obj.getString("name")
                    if (id == "bb_city_lifeline" || id == "bb_red_cross_regional" ||
                        name.contains("City Lifeline", ignoreCase = true) ||
                        name.contains("Red Cross Regional", ignoreCase = true)
                    ) {
                        continue
                    }
                    _bloodBanks.add(
                        BloodBank(
                            id = id,
                            name = name,
                            address = obj.getString("address"),
                            distanceKm = obj.optDouble("distanceKm", 0.0),
                            openHours = obj.optString("openHours", "24/7 Operations"),
                            phone = obj.optString("phone", "+91 98250 12345"),
                            bloodStockStatus = obj.optString("bloodStockStatus", "Adequate Stock: All Types")
                        )
                    )
                }
            }

            initializeDefaultStockIfEmpty()
        } catch (_: Exception) {
            // Ignore parse errors on corrupted prefs
        }
    }

    fun saveBloodBanksToPrefs() {
        try {
            val array = JSONArray()
            for (bank in _bloodBanks) {
                val obj = JSONObject()
                obj.put("id", bank.id)
                obj.put("name", bank.name)
                obj.put("address", bank.address)
                obj.put("distanceKm", bank.distanceKm)
                obj.put("openHours", bank.openHours)
                obj.put("phone", bank.phone)
                obj.put("bloodStockStatus", bank.bloodStockStatus)
                array.put(obj)
            }
            prefs.edit().putString("blood_banks_json", array.toString()).apply()
            fallbackPrefs.edit().putString("blood_banks_json", array.toString()).apply()
        } catch (_: Exception) {}
    }

    fun initializeDefaultStockIfEmpty() {
        if (_bloodStock.isEmpty()) {
            val defaults = mapOf(
                "A+" to 287,
                "A-" to 48,
                "B+" to 193,
                "B-" to 29,
                "AB+" to 112,
                "AB-" to 8,
                "O+" to 334,
                "O-" to 53
            )
            _bloodStock.putAll(defaults)
            saveStockToPrefs()
        }
    }

    fun updateBloodStock(bloodGroup: String, units: Int) {
        val maxCap = bloodStockCapacities[bloodGroup] ?: 500
        val clamped = units.coerceIn(0, maxCap)
        _bloodStock[bloodGroup] = clamped
        saveStockToPrefs()
        syncStockWithFirebase(bloodGroup, clamped)
    }

    fun incrementStock(bloodGroup: String, delta: Int) {
        val current = _bloodStock[bloodGroup] ?: 0
        updateBloodStock(bloodGroup, current + delta)
    }

    private fun syncStockWithFirebase(bloodGroup: String, units: Int) {
        val user = _userProfile.value
        if (user.role == "blood_bank" && user.id.isNotBlank()) {
            val statusSummary = _bloodStock.entries.joinToString(", ") { "${it.key}: ${it.value}" }
            firebaseService.updateBankStock(
                bankId = user.id,
                stockMap = mapOf(
                    "bloodStockStatus" to statusSummary,
                    "stock_${bloodGroup.replace("+", "Pos").replace("-", "Neg")}" to units,
                    "updatedAt" to System.currentTimeMillis()
                )
            )
        }
    }

    fun saveStockToPrefs() {
        try {
            val obj = JSONObject()
            _bloodStock.forEach { (grp, qty) ->
                obj.put(grp, qty)
            }
            prefs.edit().putString("blood_stock_json", obj.toString()).apply()
        } catch (_: Exception) {}
    }

    fun refreshEmergencyRequests(onComplete: (Int) -> Unit = {}) {
        firebaseService.fetchEmergencyRequests { fetched ->
            val registeredAt = _userProfile.value.registeredAt.takeIf { it > 0L }
                ?: prefs.getLong("registered_at_${_userProfile.value.id}", 0L).takeIf { it > 0L }
                ?: prefs.getLong("registered_at", 0L)

            val cleanList = fetched.filterNot {
                it.patientName.contains("Jane Doe", ignoreCase = true) ||
                it.hospitalName.contains("Metro General", ignoreCase = true) ||
                it.patientName.equals("any one", ignoreCase = true) ||
                it.hospitalName.equals("no one", ignoreCase = true) ||
                it.id.startsWith("emg_dummy")
            }.filter { req ->
                // User's own emergency request: always keep
                if (req.requesterId.isNotBlank() && req.requesterId == _userProfile.value.id) return@filter true

                // Only active BROADCASTING emergencies
                if (req.status != EmergencyStatus.BROADCASTING) return@filter false

                // If user registered at a specific time, exclude any request created prior to registration
                if (registeredAt > 0L) {
                    val reqTime = req.requestedAt.toLongOrNull() ?: req.createdAtMillis
                    reqTime >= registeredAt
                } else {
                    val now = System.currentTimeMillis()
                    val reqTime = req.requestedAt.toLongOrNull() ?: req.createdAtMillis
                    reqTime > 0L && (now - reqTime) <= 86400_000L
                }
            }
            _emergencyRequests.clear()
            _emergencyRequests.addAll(cleanList)
            saveEmergencyToPrefs()
            onComplete(_emergencyRequests.size)
        }
    }

    private fun getOrdinal(n: Int): String {
        return when {
            n % 100 in 11..13 -> "${n}th"
            n % 10 == 1 -> "${n}st"
            n % 10 == 2 -> "${n}nd"
            n % 10 == 3 -> "${n}rd"
            else -> "${n}th"
        }
    }

    fun extractLicenseFromAddress(addr: String): String? {
        if (addr.isBlank()) return null
        val match = Regex("""\(Lic:\s*([^)]+)\)""").find(addr)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    fun getEffectiveLicenseNumber(): String {
        val current = _userProfile.value.licenseNumber.trim()
        if (current.isNotBlank()) return current

        val fromAddr = extractLicenseFromAddress(_userProfile.value.address)
        if (!fromAddr.isNullOrBlank()) {
            _userProfile.value = _userProfile.value.copy(licenseNumber = fromAddr)
            saveProfileToPrefs()
            return fromAddr
        }

        val fromBanks = _bloodBanks.firstNotNullOfOrNull { extractLicenseFromAddress(it.address) }
        if (!fromBanks.isNullOrBlank()) {
            _userProfile.value = _userProfile.value.copy(licenseNumber = fromBanks)
            saveProfileToPrefs()
            return fromBanks
        }

        val fromPrefs = prefs.getString("saved_license_number", "")?.trim()
            ?: fallbackPrefs.getString("saved_license_number", "")?.trim()
            ?: ""
        if (fromPrefs.isNotBlank()) {
            _userProfile.value = _userProfile.value.copy(licenseNumber = fromPrefs)
            saveProfileToPrefs()
            return fromPrefs
        }

        return ""
    }

    fun updateBloodBankLicense(license: String) {
        val trimmed = license.trim()
        if (trimmed.isNotBlank()) {
            _userProfile.value = _userProfile.value.copy(licenseNumber = trimmed)
            prefs.edit().putString("saved_license_number", trimmed).apply()
            fallbackPrefs.edit().putString("saved_license_number", trimmed).apply()
            saveProfileToPrefs()
            firebaseService.saveUserProfile(_userProfile.value)
        }
    }
}

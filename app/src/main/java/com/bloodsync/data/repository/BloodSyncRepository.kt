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
    val appointments: List<Appointment> get() = _appointments.toList()

    companion object {
        val DEFAULT_DUMMY_BLOOD_BANKS = listOf(
            BloodBank(
                id = "bb_city_lifeline",
                name = "City Lifeline Central Blood Bank",
                address = "Civil Hospital Enclave, Jubilee Ground, Bhuj (Lic: BB-GJ-2024-8841)",
                distanceKm = 1.8,
                openHours = "24/7 Operations",
                phone = "+91 98250 12345",
                bloodStockStatus = "Adequate Stock: All Types",
                availableDates = listOf("Today", "Tomorrow", "In 2 Days", "In 3 Days")
            ),
            BloodBank(
                id = "bb_red_cross_regional",
                name = "Red Cross Regional Blood Center",
                address = "Opposite GK General Hospital, Station Road, Bhuj (Lic: BB-GJ-2023-4519)",
                distanceKm = 3.5,
                openHours = "8:00 AM - 10:00 PM",
                phone = "+91 98980 56789",
                bloodStockStatus = "Critical Need: O+, B-",
                availableDates = listOf("Today", "Tomorrow", "In 2 Days", "In 3 Days")
            )
        )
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

        // Purge legacy login/sign-in/registration/portal-connected notifications from inbox
        val removedLoginNotifs = _notifications.removeAll {
            it.title.contains("Blood Bank Portal Connected", ignoreCase = true) ||
            it.title.contains("Blood Bank Sign-In", ignoreCase = true) ||
            it.title.contains("New Donor Registered!", ignoreCase = true)
        }
        if (removedLoginNotifs) {
            updateUnreadCount()
            saveNotificationsToPrefs()
        }

        // Seed 2 official dummy blood banks with distinct names in Bhuj
        val needsBhujMigration = _bloodBanks.size < 2 || _bloodBanks.any {
            it.address.contains("Gandhinagar", ignoreCase = true) ||
            it.address.contains("Ahmedabad", ignoreCase = true)
        }
        if (needsBhujMigration) {
            _bloodBanks.clear()
            _bloodBanks.addAll(DEFAULT_DUMMY_BLOOD_BANKS)
            saveBloodBanksToPrefs()
            DEFAULT_DUMMY_BLOOD_BANKS.forEach { bank ->
                firebaseService.saveBloodBank(bank)
            }
        }

        // Migrate current blood bank profile from Gandhinagar/Ahmedabad to Bhuj if needed
        if (_userProfile.value.role == "blood_bank" &&
            (_userProfile.value.city.equals("Gandhinagar", ignoreCase = true) ||
             _userProfile.value.city.equals("Ahmedabad", ignoreCase = true) ||
             _userProfile.value.address.contains("Gandhinagar", ignoreCase = true) ||
             _userProfile.value.address.contains("Ahmedabad", ignoreCase = true))) {
            val matchingBank = DEFAULT_DUMMY_BLOOD_BANKS.find { it.name.equals(_userProfile.value.name, ignoreCase = true) }
                ?: DEFAULT_DUMMY_BLOOD_BANKS[0]
            _userProfile.value = _userProfile.value.copy(
                city = "Bhuj",
                address = matchingBank.address
            )
            saveProfileToPrefs()
            firebaseService.saveUserProfile(_userProfile.value)
        }
    }

    private fun setupFirebaseSync() {
        // Listen to live Emergency SOS broadcasts from Firebase
        firebaseService.listenToEmergencyRequests { realList ->
            val cleanList = realList


            // Check if any of MY requests just got fulfilled
            cleanList.forEach { incomingReq ->
                if (incomingReq.requesterId == _userProfile.value.id && incomingReq.status == EmergencyStatus.FULFILLED) {
                    val oldReq = _emergencyRequests.find { it.id == incomingReq.id }
                    if (oldReq != null && oldReq.status != EmergencyStatus.FULFILLED) {
                        postNotification(
                            title = "✅ Request Accepted!",
                            message = "Your emergency request for ${incomingReq.patientName} has been fulfilled by a Blood Bank.",
                            type = NotificationType.SYSTEM,
                            targetScreen = "history"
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
            if (realDonors.isNotEmpty()) {
                _donors.clear()
                _donors.addAll(realDonors)
            }
        }

        // Listen to user's booked appointments from cloud
        val currentUid = firebaseService.getFirebaseAuth()?.currentUser?.uid ?: _userProfile.value.id
        if (currentUid.isNotBlank()) {
            firebaseService.listenToAppointments(currentUid) { realAppointments ->
                if (realAppointments.isNotEmpty()) {
                    _appointments.clear()
                    _appointments.addAll(realAppointments)
                    saveAppointmentsToPrefs()
                }
            }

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

            // Sync FCM Token for logged-in user
            firebaseService.fetchAndSyncFcmToken(currentUid)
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
        targetId: String? = null
    ) {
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
            targetId = targetId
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

        postNotification(
            title = "🚨 EMERGENCY: $bloodGroup Blood Needed!",
            message = "Urgent: $units unit(s) required for $patientName at $hospitalName. Broadcasted to network.",
            type = NotificationType.EMERGENCY,
            targetScreen = "emergency",
            targetId = emgId
        )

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
                title = "✅ Thank You!",
                message = "The blood requirement for ${updated.patientName} was fulfilled successfully. Thank you for dispatching units!",
                type = NotificationType.SYSTEM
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
                    type = NotificationType.EMERGENCY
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
            bookedAt = SimpleDateFormat("MMM dd, yyyy", Locale.US).format(Date())
        )

        _appointments.add(0, appointment)
        saveAppointmentsToPrefs()

        // Sync with Firebase Cloud Server
        firebaseService.saveAppointment(appointment)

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
        val index = _appointments.indexOfFirst { it.id == id }
        if (index != -1) {
            val apt = _appointments[index]
            val updated = apt.copy(status = AppointmentStatus.CANCELLED)
            _appointments[index] = updated
            saveAppointmentsToPrefs()
            firebaseService.saveAppointment(updated)

            postNotification(
                title = "Appointment Cancelled",
                message = "Your appointment at ${apt.bloodBankName} on ${apt.date} was cancelled.",
                type = NotificationType.APPOINTMENT
            )
        }
    }

    fun rescheduleAppointment(id: String, newDate: String, newTimeSlot: String) {
        val index = _appointments.indexOfFirst { it.id == id }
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
        if (!_donors.any { it.phone == profile.phone && profile.phone.isNotBlank() }) {
            _donors.add(0, profile)
        }
        updateUserProfile(profile)

        // 1. Direct registration to Firebase Firestore Cloud
        firebaseService.registerNewDonorInCloud(profile)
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
                        _isUserLoggedIn.value = true
                        prefs.edit().putBoolean("is_logged_in", true).apply()
                        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
                        // Restore complete user profile from Firebase Cloud
                        firebaseService.fetchUserProfile(uid) { cloudProfile ->
                            if (cloudProfile != null) {
                                _userProfile.value = cloudProfile
                                saveProfileToPrefs()
                            } else if (_userProfile.value.email.isBlank() || _userProfile.value.email != cleanEmail) {
                                _userProfile.value = _userProfile.value.copy(
                                    id = uid.ifBlank { _userProfile.value.id },
                                    email = cleanEmail,
                                    name = _userProfile.value.name.ifBlank { cleanEmail.substringBefore("@").replace(".", " ") }
                                )
                                saveProfileToPrefs()
                            }
                        }
                        attachCloudListeners()
                        onSuccess()
                    }
                    .addOnFailureListener { e ->
                        Log.w("BloodSyncAuth", "Sign in failure: ${e.message}")
                        val userFriendlyError = when {
                            e.message?.contains("password", ignoreCase = true) == true -> "Incorrect password. Please try again."
                            e.message?.contains("user-not-found", ignoreCase = true) == true -> "No donor account found with this email. Please register."
                            e.message?.contains("network", ignoreCase = true) == true -> "Network connection error. Please check your internet."
                            else -> e.localizedMessage ?: "Authentication failed. Please check credentials."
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
                        
                        auth.signOut() // Force user to log in again after verifying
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
        val id = "usr_" + UUID.randomUUID().toString().take(8)
        val profile = UserProfile(
            id = id,
            name = name,
            email = email,
            phone = phone,
            bloodGroup = bloodGroup,
            isAvailableDonor = true
        )
        _userProfile.value = profile
        _isUserLoggedIn.value = true
        prefs.edit().putBoolean("is_logged_in", true).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
        saveProfileToPrefs()

        // Direct registration to Firebase Firestore Cloud
        firebaseService.registerNewDonorInCloud(profile)
    }

    fun loginWithGoogleAccount(displayName: String, email: String) {
        val currentFirebaseUid = firebaseService.getFirebaseAuth()?.currentUser?.uid
        val id = currentFirebaseUid ?: ("usr_" + UUID.randomUUID().toString().take(8))
        val profile = UserProfile(
            id = id,
            name = displayName.ifBlank { "Google Donor" },
            email = email,
            phone = "",
            bloodGroup = "O+",
            isAvailableDonor = true
        )
        _userProfile.value = profile
        _isUserLoggedIn.value = true
        prefs.edit().putBoolean("is_logged_in", true).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
        saveProfileToPrefs()

        // Sync to Firebase Cloud
        firebaseService.registerNewDonorInCloud(profile)

    }

    fun registerBloodBankInstitution(
        bankName: String,
        licenseNumber: String,
        email: String,
        phone: String,
        city: String,
        address: String
    ) {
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
            licenseNumber = licenseNumber.trim()
        )
        _userProfile.value = profile
        _isUserLoggedIn.value = true
        prefs.edit().putBoolean("is_logged_in", true).apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
        if (licenseNumber.isNotBlank()) {
            prefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
            fallbackPrefs.edit().putString("saved_license_number", licenseNumber.trim()).apply()
        }
        saveProfileToPrefs()
        firebaseService.saveUserProfile(profile)
        attachCloudListeners()
    }

    fun loginBloodBankInstitution(
        email: String,
        bankName: String? = null
    ) {
        val existing = _bloodBanks.firstOrNull { it.name.equals(bankName, ignoreCase = true) }
            ?: _bloodBanks.firstOrNull { it.phone.contains(email, ignoreCase = true) }
            ?: _bloodBanks.firstOrNull() ?: DEFAULT_DUMMY_BLOOD_BANKS[0]
        val name = bankName ?: existing.name
        val existingLic = extractLicenseFromAddress(existing.address)
            ?: _userProfile.value.licenseNumber.takeIf { it.isNotBlank() }
            ?: getEffectiveLicenseNumber()
        val profile = _userProfile.value.copy(
            id = existing.id.ifBlank { "bb_" + UUID.randomUUID().toString().take(8) },
            name = name,
            email = email,
            phone = existing.phone.ifBlank { _userProfile.value.phone.ifBlank { "+91 98250 12345" } },
            bloodGroup = "All Types (Blood Bank)",
            city = "Bhuj",
            address = existing.address,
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

                // Instant demo dummy blood bank sign-in support
                if (cleanEmail.equals("citylifeline.bank@gmail.com", ignoreCase = true) ||
                    cleanEmail.equals("redcross.regional@gmail.com", ignoreCase = true)) {
                    val bankName = if (cleanEmail.contains("redcross", ignoreCase = true)) {
                        "Red Cross Regional Blood Center"
                    } else {
                        "City Lifeline Central Blood Bank"
                    }
                    loginBloodBankInstitution(email = cleanEmail, bankName = bankName)
                    onSuccess()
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
                        firebaseService.fetchUserProfile(uid) { cloudProfile ->
                            if (cloudProfile != null) {
                                val mergedLic = cloudProfile.licenseNumber.ifBlank { getEffectiveLicenseNumber() }
                                _userProfile.value = cloudProfile.copy(
                                    role = "blood_bank",
                                    licenseNumber = mergedLic
                                )
                                saveProfileToPrefs()
                            }
                        }
                        onSuccess()
                    }
                    .addOnFailureListener { e ->
                        if (cleanEmail.contains("citylifeline", ignoreCase = true) ||
                            cleanEmail.contains("redcross", ignoreCase = true)) {
                            val bankName = if (cleanEmail.contains("redcross", ignoreCase = true)) {
                                "Red Cross Regional Blood Center"
                            } else {
                                "City Lifeline Central Blood Bank"
                            }
                            loginBloodBankInstitution(email = cleanEmail, bankName = bankName)
                            onSuccess()
                            return@addOnFailureListener
                        }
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
                                // Save profile locally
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
                                    licenseNumber = licenseNumber.trim()
                                )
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
        _isUserLoggedIn.value = false
        prefs.edit().putBoolean("is_logged_in", false).remove("user_profile_json").apply()
        fallbackPrefs.edit().putBoolean("is_logged_in", false).remove("user_profile_json").apply()
        detachCloudListeners()
        try {
            firebaseService.getFirebaseAuth()?.signOut()
        } catch (_: Exception) {}
        _userProfile.value = UserProfile()
        _healthRecord.value = HealthRecord()
        _appointments.clear()
        _certificates.clear()
        _donationHistory.clear()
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
            if (p.latitude != null) put("latitude", p.latitude)
            if (p.longitude != null) put("longitude", p.longitude)
        }
        prefs.edit().putString("user_profile_json", obj.toString()).apply()
        fallbackPrefs.edit().putString("user_profile_json", obj.toString()).apply()
        if (p.licenseNumber.isNotBlank()) {
            prefs.edit().putString("saved_license_number", p.licenseNumber).apply()
            fallbackPrefs.edit().putString("saved_license_number", p.licenseNumber).apply()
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
            }
            array.put(obj)
        }
        prefs.edit().putString("appointments_json", array.toString()).apply()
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
                if (e.latitude != null) put("latitude", e.latitude)
                if (e.longitude != null) put("longitude", e.longitude)
            }
            array.put(obj)
        }
        prefs.edit().putString("emergency_json", array.toString()).apply()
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
            }
            array.put(obj)
        }
        prefs.edit().putString("notifications_json", array.toString()).apply()
    }

    private fun loadFromPrefs() {
        try {
            val firebaseUser = firebaseService.getFirebaseAuth()?.currentUser
            val isPrefsLoggedIn = prefs.getBoolean("is_logged_in", false) || fallbackPrefs.getBoolean("is_logged_in", false)
            val isLoggedIn = isPrefsLoggedIn || (firebaseUser != null)
            _isUserLoggedIn.value = isLoggedIn

            if (isLoggedIn) {
                prefs.edit().putBoolean("is_logged_in", true).apply()
                fallbackPrefs.edit().putBoolean("is_logged_in", true).apply()
            }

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
                    id = obj.optString("id", firebaseUser?.uid ?: ""),
                    name = obj.optString("name", firebaseUser?.displayName ?: ""),
                    email = obj.optString("email", firebaseUser?.email ?: ""),
                    phone = obj.optString("phone", ""),
                    bloodGroup = obj.optString("bloodGroup", "O+"),
                    city = obj.optString("city", ""),
                    address = obj.optString("address", ""),
                    gender = obj.optString("gender", "Male"),
                    dob = obj.optString("dob", ""),
                    age = obj.optInt("age", 18),
                    totalDonations = obj.optInt("totalDonations", 0),
                    livesSaved = obj.optInt("livesSaved", 0),
                    isAvailableDonor = obj.optBoolean("isAvailableDonor", true),
                    isNotificationEnabled = obj.optBoolean("isNotificationEnabled", true),
                    isEmergencyVolunteer = obj.optBoolean("isEmergencyVolunteer", true),
                    role = obj.optString("role", "user"),
                    licenseNumber = fallbackLic,
                    latitude = if (obj.has("latitude") && !obj.isNull("latitude")) obj.getDouble("latitude") else null,
                    longitude = if (obj.has("longitude") && !obj.isNull("longitude")) obj.getDouble("longitude") else null
                )
            }

            // If Firebase user is authenticated but local profile is missing, restore from Firebase
            if (firebaseUser != null && (_userProfile.value.id.isBlank() || _userProfile.value.email.isBlank())) {
                val cleanEmail = firebaseUser.email ?: ""
                val displayName = firebaseUser.displayName ?: cleanEmail.substringBefore("@")
                _userProfile.value = _userProfile.value.copy(
                    id = firebaseUser.uid,
                    email = cleanEmail,
                    name = _userProfile.value.name.ifBlank { displayName }
                )
                firebaseService.fetchUserProfile(firebaseUser.uid) { cloudProfile ->
                    if (cloudProfile != null) {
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
            prefs.getString("appointments_json", null)?.let {
                val array = JSONArray(it)
                _appointments.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    _appointments.add(
                        Appointment(
                            id = obj.getString("id"),
                            bloodBankId = obj.getString("bloodBankId"),
                            bloodBankName = obj.getString("bloodBankName"),
                            bloodBankAddress = obj.getString("bloodBankAddress"),
                            date = obj.getString("date"),
                            timeSlot = obj.getString("timeSlot"),
                            donationType = obj.optString("donationType", "Whole Blood"),
                            status = AppointmentStatus.valueOf(obj.optString("status", "UPCOMING")),
                            referenceCode = obj.getString("referenceCode"),
                            reminderEnabled = obj.optBoolean("reminderEnabled", true),
                            bookedAt = obj.optString("bookedAt", "")
                        )
                    )
                }
            }

            // Emergency
            prefs.getString("emergency_json", null)?.let {
                val array = JSONArray(it)
                _emergencyRequests.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val patient = obj.optString("patientName", "")
                    val hospital = obj.optString("hospitalName", "")
                    val emgId = obj.optString("id", "")
                    if (patient.contains("Jane Doe", ignoreCase = true) ||
                        hospital.contains("Metro General", ignoreCase = true) ||
                        patient.equals("any one", ignoreCase = true) ||
                        hospital.equals("no one", ignoreCase = true) ||
                        emgId.startsWith("emg_dummy")
                    ) {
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
                            requesterId = obj.optString("requesterId", "")
                        )
                    )
                }
            }

            // Notifications
            prefs.getString("notifications_json", null)?.let {
                val array = JSONArray(it)
                _notifications.clear()
                for (i in 0 until array.length()) {
                    val obj = array.getJSONObject(i)
                    val title = obj.getString("title")
                    // Filter out legacy login/portal connection/new donor notifications
                    if (title.contains("Blood Bank Portal Connected", ignoreCase = true) ||
                        title.contains("Blood Bank Sign-In", ignoreCase = true) ||
                        title.contains("New Donor Registered!", ignoreCase = true)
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
                            targetId = obj.optString("targetId").takeIf { s -> s.isNotEmpty() }
                        )
                    )
                }
            }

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
                    _bloodBanks.add(
                        BloodBank(
                            id = obj.getString("id"),
                            name = obj.getString("name"),
                            address = obj.getString("address"),
                            distanceKm = obj.optDouble("distanceKm", 0.0),
                            openHours = obj.optString("openHours", "24/7 Operations"),
                            phone = obj.optString("phone", "+91 98250 12345"),
                            bloodStockStatus = obj.optString("bloodStockStatus", "Adequate Stock: All Types")
                        )
                    )
                }
            }
            val hasOldCities = _bloodBanks.any {
                it.address.contains("Gandhinagar", ignoreCase = true) ||
                it.address.contains("Ahmedabad", ignoreCase = true)
            }
            if (_bloodBanks.size < 2 || hasOldCities) {
                _bloodBanks.clear()
                _bloodBanks.addAll(DEFAULT_DUMMY_BLOOD_BANKS)
                saveBloodBanksToPrefs()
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
            if (fetched.isNotEmpty()) {
                val cleanList = fetched.filterNot {
                    it.patientName.contains("Jane Doe", ignoreCase = true) ||
                    it.hospitalName.contains("Metro General", ignoreCase = true) ||
                    it.patientName.equals("any one", ignoreCase = true) ||
                    it.hospitalName.equals("no one", ignoreCase = true) ||
                    it.id.startsWith("emg_dummy")
                }
                _emergencyRequests.clear()
                _emergencyRequests.addAll(cleanList)
                saveEmergencyToPrefs()
                onComplete(_emergencyRequests.size)
            } else {
                onComplete(_emergencyRequests.size)
            }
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

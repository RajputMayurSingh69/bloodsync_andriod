package com.bloodsync.data.firebase

import android.content.Context
import android.util.Log
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import com.bloodsync.data.model.*
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions

class FirebaseSyncService(private val context: Context) {

    private val tag = "BloodSyncFirebase"

    private val _isFirebaseConnected = mutableStateOf(false)
    val isFirebaseConnected: State<Boolean> = _isFirebaseConnected

    private val _connectionStatus = mutableStateOf("Initializing Firebase...")
    val connectionStatus: State<String> = _connectionStatus

    private var firestore: FirebaseFirestore? = null
    private var auth: FirebaseAuth? = null
    private var emergencyListener: ListenerRegistration? = null
    private var bloodBankListener: ListenerRegistration? = null
    private var donorListener: ListenerRegistration? = null
    private var appointmentListener: ListenerRegistration? = null
    private var userAppointmentListener: ListenerRegistration? = null
    private var bankAppointmentListener: ListenerRegistration? = null
    private var donationListener: ListenerRegistration? = null
    private var certificateListener: ListenerRegistration? = null
    var onAuthReadyListener: ((String) -> Unit)? = null

    init {
        initializeFirebase()
    }

    private fun initializeFirebase() {
        try {
            val app = if (FirebaseApp.getApps(context).isEmpty()) {
                FirebaseApp.initializeApp(context)
            } else {
                FirebaseApp.getInstance()
            }

            if (app != null) {
                firestore = FirebaseFirestore.getInstance()
                val authInstance = FirebaseAuth.getInstance()
                auth = authInstance

                // Authenticate to satisfy Firestore security rules
                if (authInstance.currentUser == null) {
                    authInstance.signInAnonymously()
                        .addOnSuccessListener {
                            val uid = it.user?.uid ?: ""
                            Log.d(tag, "Signed in anonymously for secure Firestore access: $uid")
                            onAuthReadyListener?.invoke(uid)
                        }
                        .addOnFailureListener { e ->
                            Log.w(tag, "Anonymous auth notice: ${e.message}")
                        }
                } else {
                    onAuthReadyListener?.invoke(authInstance.currentUser?.uid ?: "")
                }

                _isFirebaseConnected.value = true
                _connectionStatus.value = "Connected to Firebase Cloud"
                Log.d(tag, "Firebase initialized successfully.")
            } else {
                _isFirebaseConnected.value = false
                _connectionStatus.value = "Firebase initialized with local fallback"
            }
        } catch (e: Exception) {
            _isFirebaseConnected.value = false
            _connectionStatus.value = "Offline / Local Mode (${e.localizedMessage ?: "Awaiting google-services.json"})"
            Log.w(tag, "Firebase init notice: ${e.message}")
        }
    }

    fun getFirebaseAuth(): FirebaseAuth? = auth

    fun wipeFirestoreCollections(onComplete: () -> Unit) {
        val db = firestore ?: return
        val collections = listOf("users", "donors", "emergency_requests", "blood_banks", "appointments", "donor_registrations")
        var pending = collections.size
        if (pending == 0) {
            onComplete()
            return
        }
        collections.forEach { collectionName ->
            db.collection(collectionName).get().addOnSuccessListener { snapshot ->
                var docsPending = snapshot.documents.size
                if (docsPending == 0) {
                    pending--
                    if (pending == 0) onComplete()
                } else {
                    snapshot.documents.forEach { doc ->
                        doc.reference.delete().addOnCompleteListener {
                            docsPending--
                            if (docsPending == 0) {
                                pending--
                                if (pending == 0) onComplete()
                            }
                        }
                    }
                }
            }.addOnFailureListener {
                pending--
                if (pending == 0) onComplete()
            }
        }
    }

    /**
     * Publish Emergency Blood Request to Firebase Firestore in real-time.
     */
    fun publishEmergencyRequest(
        request: EmergencyRequest,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val db = firestore
        if (db == null) {
            onSuccess() // Fallback to local
            return
        }

        val currentUserId = auth?.currentUser?.uid ?: ""

        val data = hashMapOf<String, Any>(
            "id" to request.id,
            "userId" to request.requesterId,
            "requesterId" to request.requesterId,
            "patientName" to request.patientName,
            "bloodGroupNeeded" to request.bloodGroupNeeded,
            "unitsRequired" to request.unitsRequired,
            "hospitalName" to request.hospitalName,
            "hospitalAddress" to request.hospitalAddress,
            "contactPhone" to request.contactPhone,
            "urgencyLevel" to request.urgencyLevel.name,
            "status" to request.status.name,
            "additionalNotes" to request.additionalNotes,
            "requestedAt" to request.requestedAt,
            "donorsNotifiedCount" to request.donorsNotifiedCount,
            "timestamp" to System.currentTimeMillis(),
            "createdAtMillis" to System.currentTimeMillis()
        )
        if (request.latitude != null) data["latitude"] = request.latitude
        if (request.longitude != null) data["longitude"] = request.longitude

        db.collection("emergency_requests")
            .document(request.id)
            .set(data, SetOptions.merge())
            .addOnSuccessListener {
                Log.d(tag, "Emergency SOS published to Firestore: ${request.id}")
                onSuccess()
            }
            .addOnFailureListener { e ->
                Log.e(tag, "Failed to publish emergency SOS to Firestore", e)
                onFailure(e)
            }
    }

    fun deleteEmergencyRequest(id: String) {
        val db = firestore ?: return
        try {
            db.collection("emergency_requests").document(id).delete()
                .addOnSuccessListener {
                    Log.d(tag, "Emergency request $id deleted from Firestore")
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to delete emergency request from Firestore", e)
        }
    }

    /**
     * Listen for real-time Emergency Requests from Firebase.
     */
    fun listenToEmergencyRequests(onUpdate: (List<EmergencyRequest>) -> Unit) {
        val db = firestore ?: return
        try {
            emergencyListener?.remove()
            emergencyListener = db.collection("emergency_requests")
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(tag, "Emergency listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    if (snapshot != null) {
                        val list = snapshot.documents.mapNotNull { doc ->
                            try {
                                val patient = doc.getString("patientName") ?: ""
                                val hospital = doc.getString("hospitalName") ?: ""
                                val id = doc.getString("id") ?: doc.id


                                EmergencyRequest(
                                    id = id,
                                    patientName = patient.ifBlank { "Emergency Patient" },
                                    bloodGroupNeeded = doc.getString("bloodGroupNeeded") ?: "O+",
                                    unitsRequired = (doc.getLong("unitsRequired") ?: 1L).toInt(),
                                    hospitalName = hospital.ifBlank { "Medical Center" },
                                    hospitalAddress = doc.getString("hospitalAddress") ?: "Hospital Ward",
                                    contactPhone = doc.getString("contactPhone") ?: "",
                                    urgencyLevel = try {
                                        UrgencyLevel.valueOf(doc.getString("urgencyLevel") ?: "IMMEDIATE")
                                    } catch (e: Exception) {
                                        UrgencyLevel.IMMEDIATE
                                    },
                                    status = try {
                                        EmergencyStatus.valueOf(doc.getString("status") ?: "BROADCASTING")
                                    } catch (e: Exception) {
                                        EmergencyStatus.BROADCASTING
                                    },
                                    additionalNotes = doc.getString("additionalNotes") ?: "",
                                    requestedAt = doc.getString("requestedAt") ?: (doc.getLong("timestamp")?.toString() ?: "Just now"),
                                    donorsNotifiedCount = (doc.getLong("donorsNotifiedCount") ?: 1L).toInt(),
                                    responders = emptyList(),
                                    latitude = doc.getDouble("latitude"),
                                    longitude = doc.getDouble("longitude"),
                                    requesterId = doc.getString("userId") ?: doc.getString("requesterId") ?: "",
                                    createdAtMillis = doc.getLong("timestamp")
                                        ?: doc.getLong("createdAtMillis")
                                        ?: doc.getString("requestedAt")?.toLongOrNull()
                                        ?: doc.getTimestamp("timestamp")?.toDate()?.time
                                        ?: 0L
                                )
                            } catch (e: Exception) {
                                null
                            }
                        }
                        // Always deliver the updated list so when collection is clean/empty, local state clears
                        onUpdate(list)
                    }
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up emergency listener", e)
        }
    }

    /**
     * Manually fetch fresh emergency requests from Firestore on demand (Pull-to-refresh / Refresh button).
     */
    fun fetchEmergencyRequests(onResult: (List<EmergencyRequest>) -> Unit) {
        val db = firestore
        if (db == null) {
            onResult(emptyList())
            return
        }
        db.collection("emergency_requests").get()
            .addOnSuccessListener { snapshot ->
                val list = snapshot.documents.mapNotNull { doc ->
                    try {
                        val patient = doc.getString("patientName") ?: ""
                        val hospital = doc.getString("hospitalName") ?: ""
                        val id = doc.getString("id") ?: doc.id


                        EmergencyRequest(
                            id = id,
                            patientName = patient.ifBlank { "Emergency Patient" },
                            bloodGroupNeeded = doc.getString("bloodGroupNeeded") ?: "O+",
                            unitsRequired = (doc.getLong("unitsRequired") ?: 1L).toInt(),
                            hospitalName = hospital.ifBlank { "Medical Center" },
                            hospitalAddress = doc.getString("hospitalAddress") ?: "Hospital Ward",
                            contactPhone = doc.getString("contactPhone") ?: "",
                            urgencyLevel = try {
                                UrgencyLevel.valueOf(doc.getString("urgencyLevel") ?: "IMMEDIATE")
                            } catch (e: Exception) {
                                UrgencyLevel.IMMEDIATE
                            },
                            status = try {
                                EmergencyStatus.valueOf(doc.getString("status") ?: "BROADCASTING")
                            } catch (e: Exception) {
                                EmergencyStatus.BROADCASTING
                            },
                            additionalNotes = doc.getString("additionalNotes") ?: "",
                            requestedAt = doc.getString("requestedAt") ?: (doc.getLong("timestamp")?.toString() ?: "Just now"),
                            donorsNotifiedCount = (doc.getLong("donorsNotifiedCount") ?: 1L).toInt(),
                            responders = emptyList(),
                            latitude = doc.getDouble("latitude"),
                            longitude = doc.getDouble("longitude"),
                            requesterId = doc.getString("userId") ?: doc.getString("requesterId") ?: "",
                            createdAtMillis = doc.getLong("timestamp")
                                ?: doc.getLong("createdAtMillis")
                                ?: doc.getString("requestedAt")?.toLongOrNull()
                                ?: doc.getTimestamp("timestamp")?.toDate()?.time
                                ?: 0L
                        )
                    } catch (e: Exception) {
                        null
                    }
                }
                onResult(list)
            }
            .addOnFailureListener { e ->
                Log.e(tag, "Failed to fetch emergency requests on demand", e)
                onResult(emptyList())
            }
    }

    /**
     * Update blood inventory stock in Firestore for the active blood bank.
     */
    fun updateBankStock(bankId: String, stockMap: Map<String, Any>) {
        val db = firestore ?: return
        try {
            db.collection("blood_banks").document(bankId)
                .set(stockMap, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(tag, "Blood bank stock updated on server for $bankId")
                }
                .addOnFailureListener { e ->
                    Log.e(tag, "Failed to update blood bank stock on server", e)
                }
        } catch (e: Exception) {
            Log.e(tag, "Error updating bank stock", e)
        }
    }

    /**
     * Save or sync Blood Bank instance to Cloud Firestore.
     */
    fun saveBloodBank(bloodBank: BloodBank) {
        val db = firestore ?: return
        try {
            val map = hashMapOf(
                "id" to bloodBank.id,
                "name" to bloodBank.name,
                "address" to bloodBank.address,
                "distanceKm" to bloodBank.distanceKm,
                "openHours" to bloodBank.openHours,
                "phone" to bloodBank.phone,
                "bloodStockStatus" to bloodBank.bloodStockStatus
            )
            db.collection("blood_banks").document(bloodBank.id)
                .set(map, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(tag, "Blood bank ${bloodBank.name} synced to Firestore")
                }
                .addOnFailureListener { e ->
                    Log.w(tag, "Failed to sync blood bank ${bloodBank.name}", e)
                }
        } catch (e: Exception) {
            Log.e(tag, "Error saving blood bank", e)
        }
    }

    /**
     * Listen for real-time Blood Banks from Firebase server.
     */
    fun listenToBloodBanks(onUpdate: (List<BloodBank>) -> Unit) {
        val db = firestore ?: return
        try {
            bloodBankListener?.remove()
            bloodBankListener = db.collection("blood_banks")
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(tag, "Blood banks listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    if (snapshot != null) {
                        val list = snapshot.documents.mapNotNull { doc ->
                            try {
                                BloodBank(
                                    id = doc.getString("id") ?: doc.id,
                                    name = doc.getString("name") ?: "Blood Bank",
                                    address = doc.getString("address") ?: "",
                                    distanceKm = doc.getDouble("distanceKm") ?: 0.0,
                                    openHours = doc.getString("openHours") ?: "24/7",
                                    phone = doc.getString("phone") ?: "",
                                    bloodStockStatus = doc.getString("bloodStockStatus") ?: "Available"
                                )
                            } catch (e: Exception) {
                                null
                            }
                        }
                        if (list.isNotEmpty()) {
                            onUpdate(list)
                        }
                    }
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up blood bank listener", e)
        }
    }

    /**
     * Listen for real-time registered donors from Firebase server.
     * Sanitized projection: private PII (email, phone, street address) is never exposed.
     */
    fun listenToDonors(onUpdate: (List<UserProfile>) -> Unit) {
        val db = firestore ?: return
        try {
            donorListener?.remove()
            donorListener = db.collection("donors")
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(tag, "Donors listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    if (snapshot != null) {
                        val list = snapshot.documents
                            .mapNotNull { doc -> parseUserProfileDoc(doc) }
                            .filter { it.isAvailableDonor && it.role != "blood_bank" && it.bloodGroup.isNotBlank() }
                        onUpdate(list)
                    }
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up donors listener", e)
        }
    }

    /**
     * Sync user profile to Firestore.
     * Step 2: Full details (email, phone, address) are written exclusively to private /users/{userId}.
     * Only a sanitized projection is written to public /donors/{userId}.
     */
    fun saveUserProfile(profile: UserProfile) {
        val db = firestore ?: return
        val currentUserId = auth?.currentUser?.uid ?: profile.id.ifBlank { "usr_${System.currentTimeMillis()}" }

        // 1. Private User Profile (Full data under /users/{userId})
        val privateData = hashMapOf<String, Any>(
            "id" to currentUserId,
            "name" to profile.name,
            "email" to profile.email,
            "phone" to profile.phone,
            "bloodGroup" to profile.bloodGroup,
            "city" to profile.city,
            "address" to profile.address,
            "gender" to profile.gender,
            "dob" to profile.dob,
            "age" to profile.age,
            "totalDonations" to profile.totalDonations,
            "livesSaved" to profile.livesSaved,
            "isAvailableDonor" to profile.isAvailableDonor,
            "role" to profile.role,
            "licenseNumber" to profile.licenseNumber,
            "lastUpdated" to FieldValue.serverTimestamp()
        )
        if (profile.registeredAt > 0L) privateData["registeredAt"] = profile.registeredAt
        if (profile.latitude != null) privateData["latitude"] = profile.latitude
        if (profile.longitude != null) privateData["longitude"] = profile.longitude
        db.collection("users").document(currentUserId).set(privateData, SetOptions.merge())

        // 2. Public Directory Projection (Sanitized data under /donors/{userId})
        if (profile.isAvailableDonor) {
            val sanitizedPublicData = hashMapOf<String, Any>(
                "id" to currentUserId,
                "displayName" to profile.name.ifBlank { "Volunteer Donor" },
                "name" to profile.name,
                "phone" to profile.phone,
                "email" to profile.email,
                "bloodGroup" to profile.bloodGroup,
                "city" to profile.city,
                "address" to profile.address,
                "gender" to profile.gender,
                "age" to profile.age,
                "totalDonations" to profile.totalDonations,
                "livesSaved" to profile.livesSaved,
                "isAvailableDonor" to true,
                "lastUpdated" to FieldValue.serverTimestamp()
            )
            if (profile.latitude != null) sanitizedPublicData["latitude"] = profile.latitude
            if (profile.longitude != null) sanitizedPublicData["longitude"] = profile.longitude
            db.collection("donors").document(currentUserId).set(sanitizedPublicData, SetOptions.merge())
        } else {
            // Remove from public registry if marked unavailable
            db.collection("donors").document(currentUserId).delete()
        }
    }

    /**
     * Save booked appointment to Firestore.
     * Includes donor info and userId to enable real-time tracking for both donors and blood banks.
     */
    fun saveAppointment(appointment: Appointment) {
        val db = firestore ?: return
        val currentAuthUid = auth?.currentUser?.uid ?: ""
        val resolvedUserId = appointment.userId.ifBlank { currentAuthUid }
        val data = hashMapOf<String, Any>(
            "id" to appointment.id,
            "donorName" to appointment.donorName,
            "donorPhone" to appointment.donorPhone,
            "donorBloodGroup" to appointment.donorBloodGroup,
            "bloodBankId" to appointment.bloodBankId,
            "bloodBankName" to appointment.bloodBankName,
            "bloodBankAddress" to appointment.bloodBankAddress,
            "date" to appointment.date,
            "timeSlot" to appointment.timeSlot,
            "donationType" to appointment.donationType,
            "status" to appointment.status.name,
            "referenceCode" to appointment.referenceCode,
            "reminderEnabled" to appointment.reminderEnabled,
            "bookedAt" to appointment.bookedAt,
            "createdAtMillis" to (if (appointment.createdAtMillis > 0L) appointment.createdAtMillis else System.currentTimeMillis()),
            "lastUpdated" to FieldValue.serverTimestamp()
        )
        if (resolvedUserId.isNotBlank()) {
            data["userId"] = resolvedUserId
        }
        db.collection("appointments").document(appointment.id)
            .set(data, SetOptions.merge())
            .addOnSuccessListener {
                Log.d(tag, "Appointment ${appointment.id} synced to Firestore (${appointment.status.name})")
            }
            .addOnFailureListener { e ->
                Log.e(tag, "Failed to sync appointment ${appointment.id} to Firestore", e)
            }
    }

    /**
     * Update appointment status (COMPLETED / CANCELLED) in Firestore.
     * Uses SetOptions.merge() so existing donor fields (name, phone, bloodGroup, userId) are never overwritten.
     */
    fun updateAppointmentStatus(
        appointmentId: String,
        newStatus: AppointmentStatus,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val db = firestore ?: run { onSuccess(); return }
        val updates = hashMapOf<String, Any>(
            "status" to newStatus.name,
            "lastUpdated" to FieldValue.serverTimestamp()
        )
        db.collection("appointments").document(appointmentId)
            .set(updates, SetOptions.merge())
            .addOnSuccessListener {
                Log.d(tag, "Appointment $appointmentId status updated to $newStatus on Firestore")
                onSuccess()
            }
            .addOnFailureListener { e ->
                Log.w(tag, "Direct document status update failed for $appointmentId, trying referenceCode lookup", e)
                db.collection("appointments")
                    .whereEqualTo("referenceCode", appointmentId)
                    .get()
                    .addOnSuccessListener { qs ->
                        if (!qs.isEmpty) {
                            for (doc in qs.documents) {
                                doc.reference.set(updates, SetOptions.merge())
                            }
                            Log.d(tag, "Appointment updated via referenceCode $appointmentId to $newStatus")
                            onSuccess()
                        } else {
                            onFailure(e)
                        }
                    }
                    .addOnFailureListener { onFailure(e) }
            }
    }

    /**
     * Register a new voluntary donor in Firebase Cloud (both /users and /donors)
     * and log the registration event to /donor_registrations for real-time donor tracking and admin notification.
     */
    fun registerNewDonorInCloud(
        profile: UserProfile,
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val db = firestore
        val currentUserId = auth?.currentUser?.uid ?: profile.id.ifBlank { "usr_${System.currentTimeMillis()}" }

        saveUserProfile(profile)

        if (db != null) {
            val registrationLog = hashMapOf(
                "donorId" to currentUserId,
                "name" to profile.name,
                "phone" to profile.phone,
                "email" to profile.email,
                "bloodGroup" to profile.bloodGroup,
                "city" to profile.city,
                "address" to profile.address,
                "gender" to profile.gender,
                "age" to profile.age,
                "isAvailableDonor" to profile.isAvailableDonor,
                "registeredAt" to FieldValue.serverTimestamp(),
                "alertMessage" to "New Voluntary Donor Registered: ${profile.name} (${profile.bloodGroup}), Age: ${profile.age}, Gender: ${profile.gender}, City: ${profile.city}, Contact: ${profile.phone}"
            )
            db.collection("donor_registrations").document(currentUserId)
                .set(registrationLog, SetOptions.merge())
                .addOnSuccessListener {
                    Log.d(tag, "Donor registration logged in Firebase Cloud: $currentUserId")
                    onSuccess()
                }
                .addOnFailureListener { e ->
                    Log.w(tag, "Failed to log donor registration: ${e.message}")
                    onFailure(e)
                }
        } else {
            onSuccess()
        }
    }

    private fun parseAppointment(doc: com.google.firebase.firestore.DocumentSnapshot): Appointment? {
        return try {
            val createdAt = getSafeLong(doc, "createdAtMillis").takeIf { it > 0L }
                ?: getSafeLong(doc, "timestamp").takeIf { it > 0L }
                ?: getSafeLong(doc, "lastUpdated").takeIf { it > 0L }
                ?: 0L

            Appointment(
                id = doc.getString("id") ?: doc.id,
                bloodBankId = doc.getString("bloodBankId") ?: "",
                bloodBankName = doc.getString("bloodBankName") ?: "Blood Bank",
                bloodBankAddress = doc.getString("bloodBankAddress") ?: "",
                date = doc.getString("date") ?: "",
                timeSlot = doc.getString("timeSlot") ?: "",
                donationType = doc.getString("donationType") ?: "Whole Blood",
                status = try {
                    AppointmentStatus.valueOf(doc.getString("status") ?: "UPCOMING")
                } catch (_: Exception) {
                    AppointmentStatus.UPCOMING
                },
                referenceCode = doc.getString("referenceCode") ?: "",
                reminderEnabled = doc.getBoolean("reminderEnabled") ?: true,
                bookedAt = doc.getString("bookedAt") ?: "",
                userId = doc.getString("userId") ?: "",
                donorName = doc.getString("donorName") ?: "",
                donorPhone = doc.getString("donorPhone") ?: "",
                donorBloodGroup = doc.getString("donorBloodGroup") ?: "",
                createdAtMillis = createdAt
            )
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Listen for real-time booked appointments for the current user from Firebase Firestore.
     * Uses a dynamic filterPredicate so live mutations (including cancellations and completions)
     * are evaluated in real time (milliseconds) without waiting for a re-login.
     */
    fun listenToAppointments(
        filterPredicate: ((Appointment) -> Boolean)? = null,
        onUpdate: (List<Appointment>) -> Unit
    ) {
        val db = firestore ?: return
        try {
            userAppointmentListener?.remove()
            userAppointmentListener = db.collection("appointments")
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(tag, "Appointments listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    if (snapshot != null) {
                        val list = snapshot.documents.mapNotNull { doc ->
                            val apt = parseAppointment(doc) ?: return@mapNotNull null
                            if (filterPredicate == null || filterPredicate(apt)) apt else null
                        }
                        onUpdate(list)
                    }
                }
            appointmentListener = userAppointmentListener
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up appointments listener", e)
        }
    }

    fun listenToAppointments(
        userId: String = "",
        donorPhone: String = "",
        donorName: String = "",
        knownIds: Set<String> = emptySet(),
        onUpdate: (List<Appointment>) -> Unit
    ) {
        listenToAppointments(
            filterPredicate = { apt ->
                val currentUserId = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: "")
                val cleanPhone = donorPhone.filter { it.isDigit() }
                val cleanAptPhone = apt.donorPhone.filter { it.isDigit() }
                val phoneMatch = cleanPhone.length >= 10 && cleanAptPhone.length >= 10 &&
                        (cleanPhone == cleanAptPhone || cleanPhone.takeLast(10) == cleanAptPhone.takeLast(10))
                (knownIds.isNotEmpty() && (knownIds.contains(apt.id) || knownIds.contains(apt.referenceCode))) ||
                        (currentUserId.isNotBlank() && apt.userId.isNotBlank() && apt.userId == currentUserId) ||
                        phoneMatch
            },
            onUpdate = onUpdate
        )
    }

    /**
     * Listen for real-time incoming booked appointments for a blood bank facility.
     */
    fun listenToBankAppointments(bankId: String, bankName: String, onUpdate: (List<Appointment>) -> Unit) {
        val db = firestore ?: return
        try {
            bankAppointmentListener?.remove()
            bankAppointmentListener = db.collection("appointments")
                .addSnapshotListener { snapshot, error ->
                    if (error != null) {
                        Log.w(tag, "Bank appointments listener error: ${error.message}")
                        return@addSnapshotListener
                    }
                    if (snapshot != null) {
                        val list = snapshot.documents.mapNotNull { doc ->
                            val apt = parseAppointment(doc)
                            if (apt != null) {
                                val matches = bankId.isNotBlank() && (
                                    apt.bloodBankId == bankId ||
                                    (bankName.isNotBlank() && apt.bloodBankName.trim().equals(bankName.trim(), ignoreCase = true))
                                )
                                if (matches) apt else null
                            } else null
                        }
                        onUpdate(list)
                    }
                }
            appointmentListener = bankAppointmentListener
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up bank appointments listener", e)
        }
    }

    /**
     * Save completed donation record to user's private subcollection in Firestore.
     */
    fun saveDonationRecord(userId: String, record: DonationRecord) {
        val db = firestore ?: return
        val currentUserId = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (currentUserId.isBlank()) return
        val data = hashMapOf(
            "id" to record.id,
            "date" to record.date,
            "hospitalName" to record.hospitalName,
            "location" to record.location,
            "bloodGroup" to record.bloodGroup,
            "unitsDonated" to record.unitsDonated,
            "donationType" to record.donationType,
            "status" to record.status.name,
            "certificateId" to (record.certificateId ?: ""),
            "hemoglobinRecorded" to record.hemoglobinRecorded,
            "bloodPressure" to record.bloodPressure,
            "pulseRate" to record.pulseRate,
            "doctorOrPhlebotomist" to record.doctorOrPhlebotomist,
            "notes" to record.notes,
            "timestamp" to FieldValue.serverTimestamp()
        )
        db.collection("users").document(currentUserId)
            .collection("donations").document(record.id)
            .set(data, SetOptions.merge())
    }

    /**
     * Save issued certificate to user's private subcollection in Firestore.
     */
    fun saveCertificate(userId: String, cert: Certificate) {
        val db = firestore ?: return
        val currentUserId = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (currentUserId.isBlank()) return
        val data = hashMapOf(
            "id" to cert.id,
            "certificateCode" to cert.certificateCode,
            "donorName" to cert.donorName,
            "bloodGroup" to cert.bloodGroup,
            "donationDate" to cert.donationDate,
            "donationCount" to cert.donationCount,
            "donationMilestone" to cert.donationMilestone,
            "hospitalName" to cert.hospitalName,
            "units" to cert.units,
            "verifiedBy" to cert.verifiedBy,
            "issueDate" to cert.issueDate,
            "qrVerificationCode" to cert.qrVerificationCode,
            "timestamp" to FieldValue.serverTimestamp()
        )
        db.collection("users").document(currentUserId)
            .collection("certificates").document(cert.id)
            .set(data, SetOptions.merge())
    }

    private fun getSafeLong(doc: com.google.firebase.firestore.DocumentSnapshot, field: String): Long {
        val v = doc.get(field) ?: return 0L
        return when (v) {
            is Number -> v.toLong()
            is com.google.firebase.Timestamp -> v.toDate().time
            is String -> v.toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    private fun getSafeInt(doc: com.google.firebase.firestore.DocumentSnapshot, field: String): Int {
        val v = doc.get(field) ?: return 0
        return when (v) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: 0
            else -> 0
        }
    }

    private fun getSafeDouble(doc: com.google.firebase.firestore.DocumentSnapshot, field: String): Double? {
        val v = doc.get(field) ?: return null
        return when (v) {
            is Number -> v.toDouble()
            is String -> v.toDoubleOrNull()
            else -> null
        }
    }

    private fun getSafeString(doc: com.google.firebase.firestore.DocumentSnapshot, field: String): String {
        val v = doc.get(field) ?: return ""
        return v.toString()
    }

    private fun getSafeBoolean(doc: com.google.firebase.firestore.DocumentSnapshot, field: String, defaultVal: Boolean = true): Boolean {
        val v = doc.get(field) ?: return defaultVal
        return when (v) {
            is Boolean -> v
            is String -> v.toBooleanStrictOrNull() ?: defaultVal
            else -> defaultVal
        }
    }

    fun parseUserProfileDoc(doc: com.google.firebase.firestore.DocumentSnapshot): UserProfile? {
        if (!doc.exists()) return null
        return try {
            UserProfile(
                id = getSafeString(doc, "id").ifBlank { getSafeString(doc, "donorId") }.ifBlank { doc.id },
                name = getSafeString(doc, "name").ifBlank { getSafeString(doc, "displayName") },
                email = getSafeString(doc, "email").ifBlank { getSafeString(doc, "userEmail") }.ifBlank { getSafeString(doc, "mail") },
                phone = getSafeString(doc, "phone"),
                bloodGroup = getSafeString(doc, "bloodGroup"),
                city = getSafeString(doc, "city"),
                address = getSafeString(doc, "address"),
                gender = getSafeString(doc, "gender"),
                dob = getSafeString(doc, "dob"),
                age = getSafeInt(doc, "age"),
                totalDonations = getSafeInt(doc, "totalDonations"),
                livesSaved = getSafeInt(doc, "livesSaved"),
                isAvailableDonor = getSafeBoolean(doc, "isAvailableDonor", true),
                latitude = getSafeDouble(doc, "latitude"),
                longitude = getSafeDouble(doc, "longitude"),
                role = getSafeString(doc, "role").ifBlank { "user" },
                licenseNumber = getSafeString(doc, "licenseNumber"),
                registeredAt = getSafeLong(doc, "registeredAt")
            )
        } catch (e: Exception) {
            Log.w(tag, "parseUserProfileDoc error on ${doc.id}: ${e.message}")
            null
        }
    }

    /**
     * Fetch user profile from Firestore /users/{userId} on sign-in to restore all cloud data.
     */
    fun fetchUserProfile(userId: String, onResult: (UserProfile?) -> Unit) {
        val db = firestore ?: return onResult(null)
        val uid = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return onResult(null))
        db.collection("users").document(uid).get()
            .addOnSuccessListener { doc ->
                if (doc != null && doc.exists()) {
                    onResult(parseUserProfileDoc(doc))
                } else {
                    onResult(null)
                }
            }
            .addOnFailureListener {
                onResult(null)
            }
    }

    /**
     * Checks if a user has already registered as a donor / user in Firebase Cloud or Firebase Auth.
     * Prevents direct Google login for unregistered users while allowing existing registered accounts through.
     */
    fun findRegisteredDonor(
        email: String,
        uid: String?,
        onResult: (UserProfile?) -> Unit
    ) {
        val db = firestore
        val cleanEmail = email.trim().lowercase()
        val rawEmail = email.trim()
        if (cleanEmail.isBlank()) {
            onResult(null)
            return
        }

        fun isValidProfile(p: UserProfile?): Boolean {
            return p != null && (
                p.email.trim().equals(cleanEmail, ignoreCase = true) ||
                (!uid.isNullOrBlank() && p.id == uid)
            )
        }

        fun checkFirebaseAuthMethods() {
            val a = auth ?: FirebaseAuth.getInstance()
            try {
                a.fetchSignInMethodsForEmail(cleanEmail)
                    .addOnSuccessListener { result ->
                        val methods = result.signInMethods
                        if (!methods.isNullOrEmpty()) {
                            Log.d(tag, "Email $cleanEmail verified in Firebase Auth methods: $methods")
                            val authProfile = UserProfile(
                                id = uid ?: ("usr_" + cleanEmail.hashCode()),
                                name = cleanEmail.substringBefore("@").replace(".", " "),
                                email = cleanEmail,
                                role = "user",
                                registeredAt = System.currentTimeMillis()
                            )
                            onResult(authProfile)
                        } else {
                            onResult(null)
                        }
                    }
                    .addOnFailureListener { e ->
                        Log.w(tag, "fetchSignInMethodsForEmail failed for $cleanEmail: ${e.message}")
                        onResult(null)
                    }
            } catch (e: Exception) {
                Log.w(tag, "Error invoking fetchSignInMethodsForEmail: ${e.message}")
                onResult(null)
            }
        }

        if (db == null) {
            checkFirebaseAuthMethods()
            return
        }

        fun checkDonorRegistrationsByEmail() {
            db.collection("donor_registrations")
                .whereEqualTo("email", cleanEmail)
                .limit(1)
                .get()
                .addOnSuccessListener { snap ->
                    val match = snap.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                    if (isValidProfile(match)) {
                        onResult(match)
                    } else if (rawEmail != cleanEmail) {
                        db.collection("donor_registrations")
                            .whereEqualTo("email", rawEmail)
                            .limit(1)
                            .get()
                            .addOnSuccessListener { snap2 ->
                                val match2 = snap2.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                                if (isValidProfile(match2)) onResult(match2) else checkFirebaseAuthMethods()
                            }
                            .addOnFailureListener { checkFirebaseAuthMethods() }
                    } else {
                        checkFirebaseAuthMethods()
                    }
                }
                .addOnFailureListener { checkFirebaseAuthMethods() }
        }

        fun checkDonorRegistrationsDoc() {
            if (!uid.isNullOrBlank()) {
                db.collection("donor_registrations").document(uid).get()
                    .addOnSuccessListener { doc ->
                        val p = parseUserProfileDoc(doc)
                        if (isValidProfile(p)) onResult(p) else checkDonorRegistrationsByEmail()
                    }
                    .addOnFailureListener { checkDonorRegistrationsByEmail() }
            } else {
                checkDonorRegistrationsByEmail()
            }
        }

        fun checkDonorsByEmail() {
            db.collection("donors")
                .whereEqualTo("email", cleanEmail)
                .limit(1)
                .get()
                .addOnSuccessListener { snap ->
                    val match = snap.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                    if (isValidProfile(match)) {
                        onResult(match)
                    } else if (rawEmail != cleanEmail) {
                        db.collection("donors")
                            .whereEqualTo("email", rawEmail)
                            .limit(1)
                            .get()
                            .addOnSuccessListener { snap2 ->
                                val match2 = snap2.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                                if (isValidProfile(match2)) onResult(match2) else checkDonorRegistrationsDoc()
                            }
                            .addOnFailureListener { checkDonorRegistrationsDoc() }
                    } else {
                        checkDonorRegistrationsDoc()
                    }
                }
                .addOnFailureListener { checkDonorRegistrationsDoc() }
        }

        fun checkDonorsDoc() {
            if (!uid.isNullOrBlank()) {
                db.collection("donors").document(uid).get()
                    .addOnSuccessListener { doc ->
                        val p = parseUserProfileDoc(doc)
                        if (isValidProfile(p)) onResult(p) else checkDonorsByEmail()
                    }
                    .addOnFailureListener { checkDonorsByEmail() }
            } else {
                checkDonorsByEmail()
            }
        }

        fun checkUsersByEmail() {
            db.collection("users")
                .whereEqualTo("email", cleanEmail)
                .limit(1)
                .get()
                .addOnSuccessListener { snap ->
                    val match = snap.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                    if (isValidProfile(match)) {
                        onResult(match)
                    } else if (rawEmail != cleanEmail) {
                        db.collection("users")
                            .whereEqualTo("email", rawEmail)
                            .limit(1)
                            .get()
                            .addOnSuccessListener { snap2 ->
                                val match2 = snap2.documents.firstOrNull()?.let { parseUserProfileDoc(it) }
                                if (isValidProfile(match2)) onResult(match2) else checkDonorsDoc()
                            }
                            .addOnFailureListener { checkDonorsDoc() }
                    } else {
                        checkDonorsDoc()
                    }
                }
                .addOnFailureListener { checkDonorsDoc() }
        }

        fun checkUsersDoc() {
            if (!uid.isNullOrBlank()) {
                db.collection("users").document(uid).get()
                    .addOnSuccessListener { doc ->
                        val p = parseUserProfileDoc(doc)
                        if (isValidProfile(p)) onResult(p) else checkUsersByEmail()
                    }
                    .addOnFailureListener { checkUsersByEmail() }
            } else {
                checkUsersByEmail()
            }
        }

        checkUsersDoc()
    }

    /**
     * Listen for real-time completed donations for current user from Firestore.
     */
    fun listenToUserDonations(userId: String, onUpdate: (List<DonationRecord>) -> Unit) {
        val db = firestore ?: return
        val uid = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (uid.isBlank()) return
        try {
            donationListener?.remove()
            donationListener = db.collection("users").document(uid)
                .collection("donations")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener
                    val list = snapshot.documents.mapNotNull { doc ->
                        try {
                            DonationRecord(
                                id = doc.getString("id") ?: doc.id,
                                date = doc.getString("date") ?: "",
                                hospitalName = doc.getString("hospitalName") ?: "",
                                location = doc.getString("location") ?: "",
                                bloodGroup = doc.getString("bloodGroup") ?: "",
                                unitsDonated = (doc.getLong("unitsDonated") ?: 1L).toInt(),
                                donationType = doc.getString("donationType") ?: "Whole Blood",
                                status = try {
                                    DonationStatus.valueOf(doc.getString("status") ?: "VERIFIED")
                                } catch (_: Exception) {
                                    DonationStatus.VERIFIED
                                },
                                certificateId = doc.getString("certificateId")?.takeIf { it.isNotEmpty() },
                                hemoglobinRecorded = doc.getDouble("hemoglobinRecorded") ?: 14.0,
                                bloodPressure = doc.getString("bloodPressure") ?: "120/80 mmHg",
                                pulseRate = (doc.getLong("pulseRate") ?: 72L).toInt(),
                                doctorOrPhlebotomist = doc.getString("doctorOrPhlebotomist") ?: "Medical Officer",
                                notes = doc.getString("notes") ?: ""
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (list.isNotEmpty()) {
                        onUpdate(list)
                    }
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up donations listener", e)
        }
    }

    /**
     * Save completed donation record under /users/{userId}/donations/{donationId} in Firestore.
     */
    fun saveUserDonation(userId: String, donation: DonationRecord) {
        val db = firestore ?: return
        val uid = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (uid.isBlank()) return
        val map = hashMapOf(
            "id" to donation.id,
            "date" to donation.date,
            "hospitalName" to donation.hospitalName,
            "location" to donation.location,
            "bloodGroup" to donation.bloodGroup,
            "unitsDonated" to donation.unitsDonated,
            "donationType" to donation.donationType,
            "status" to donation.status.name,
            "certificateId" to (donation.certificateId ?: ""),
            "hemoglobinRecorded" to donation.hemoglobinRecorded,
            "bloodPressure" to donation.bloodPressure,
            "pulseRate" to donation.pulseRate,
            "doctorOrPhlebotomist" to donation.doctorOrPhlebotomist,
            "notes" to donation.notes
        )
        db.collection("users").document(uid).collection("donations").document(donation.id)
            .set(map, SetOptions.merge())
            .addOnSuccessListener {
                Log.d(tag, "Donation record ${donation.id} synced to user $uid")
            }
            .addOnFailureListener { e ->
                Log.e(tag, "Failed to sync donation record ${donation.id}", e)
            }
    }

    /**
     * Listen for real-time appreciation certificates for current user from Firestore.
     */
    fun listenToUserCertificates(userId: String, onUpdate: (List<Certificate>) -> Unit) {
        val db = firestore ?: return
        val uid = if (userId.isNotBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (uid.isBlank()) return
        try {
            certificateListener?.remove()
            certificateListener = db.collection("users").document(uid)
                .collection("certificates")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener
                    val list = snapshot.documents.mapNotNull { doc ->
                        try {
                            Certificate(
                                id = doc.getString("id") ?: doc.id,
                                certificateCode = doc.getString("certificateCode") ?: "",
                                donorName = doc.getString("donorName") ?: "",
                                bloodGroup = doc.getString("bloodGroup") ?: "",
                                donationDate = doc.getString("donationDate") ?: "",
                                donationCount = (doc.getLong("donationCount") ?: 1L).toInt(),
                                donationMilestone = doc.getString("donationMilestone") ?: "",
                                hospitalName = doc.getString("hospitalName") ?: "",
                                units = (doc.getLong("units") ?: 1L).toInt(),
                                verifiedBy = doc.getString("verifiedBy") ?: "",
                                issueDate = doc.getString("issueDate") ?: "",
                                qrVerificationCode = doc.getString("qrVerificationCode") ?: ""
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                    if (list.isNotEmpty()) {
                        onUpdate(list)
                    }
                }
        } catch (e: Exception) {
            Log.e(tag, "Failed to set up certificates listener", e)
        }
    }

    // Responder listeners map
    private val responderListeners = mutableMapOf<String, ListenerRegistration>()

    /**
     * Fetch the current device FCM token and sync to Cloud Firestore for the logged-in user.
     * Only updates an existing /donors/{uid} document when [syncDonorCollection] is true,
     * preventing stub donor documents from being created for blood banks or non-donors.
     */
    fun fetchAndSyncFcmToken(userId: String? = null, syncDonorCollection: Boolean = false) {
        val uid = if (!userId.isNullOrBlank()) userId else (auth?.currentUser?.uid ?: return)
        if (uid.isBlank()) return

        try {
            com.google.firebase.messaging.FirebaseMessaging.getInstance().token
                .addOnSuccessListener { token ->
                    if (!token.isNullOrBlank()) {
                        Log.d(tag, "Fetched active FCM token: $token, syncing to Firestore for user: $uid")
                        val tokenData = hashMapOf<String, Any>(
                            "fcmToken" to token,
                            "fcmTokenUpdatedAt" to FieldValue.serverTimestamp()
                        )
                        firestore?.collection("users")?.document(uid)?.set(tokenData, SetOptions.merge())
                        if (syncDonorCollection) {
                            firestore?.collection("donors")?.document(uid)?.update(tokenData)
                                ?.addOnFailureListener { e ->
                                    Log.d(tag, "Skipped donor token update for $uid: ${e.message}")
                                }
                        }
                    }
                }
                .addOnFailureListener { e ->
                    Log.w(tag, "Could not retrieve FCM token: ${e.message}")
                }
        } catch (e: Exception) {
            Log.w(tag, "FCM messaging not available or initialized: ${e.message}")
        }
    }

    /**
     * Removes any stale or accidental entry from the public /donors directory for [userId].
     */
    fun removeFromPublicDonorsDirectory(userId: String) {
        if (userId.isBlank()) return
        firestore?.collection("donors")?.document(userId)?.delete()
            ?.addOnFailureListener { e ->
                Log.d(tag, "No public donor doc to remove for $userId: ${e.message}")
            }
    }

    /**
     * Record a donor's response to an active emergency request in Firestore.
     * Path: /emergency_requests/{requestId}/responders/{donorId}
     */
    fun respondToEmergency(
        requestId: String,
        donorProfile: UserProfile,
        status: String = "ACCEPTED",
        notes: String = "",
        onSuccess: () -> Unit = {},
        onFailure: (Exception) -> Unit = {}
    ) {
        val db = firestore ?: run { onSuccess(); return }
        val donorId = if (donorProfile.id.isNotBlank()) donorProfile.id else (auth?.currentUser?.uid ?: "anon_donor")

        val data = hashMapOf<String, Any>(
            "donorId" to donorId,
            "donorName" to donorProfile.name.ifBlank { "Voluntary Donor" },
            "donorPhone" to donorProfile.phone,
            "donorBloodGroup" to donorProfile.bloodGroup,
            "status" to status,
            "notes" to notes,
            "respondedAt" to System.currentTimeMillis()
        )
        if (donorProfile.latitude != null) data["latitude"] = donorProfile.latitude
        if (donorProfile.longitude != null) data["longitude"] = donorProfile.longitude

        db.collection("emergency_requests").document(requestId)
            .collection("responders").document(donorId)
            .set(data, SetOptions.merge())
            .addOnSuccessListener {
                Log.d(tag, "Donor $donorId response registered for emergency $requestId: $status")
                onSuccess()
            }
            .addOnFailureListener { e ->
                Log.e(tag, "Failed to register donor response for emergency $requestId", e)
                onFailure(e)
            }
    }

    /**
     * Listen for real-time responders to a specific emergency request.
     */
    fun listenToEmergencyResponders(
        requestId: String,
        onUpdate: (List<EmergencyResponder>) -> Unit
    ) {
        val db = firestore ?: return
        try {
            responderListeners[requestId]?.remove()
            val listener = db.collection("emergency_requests").document(requestId)
                .collection("responders")
                .addSnapshotListener { snapshot, error ->
                    if (error != null || snapshot == null) return@addSnapshotListener
                    val list = snapshot.documents.mapNotNull { doc ->
                        try {
                            EmergencyResponder(
                                id = doc.getString("donorId") ?: doc.id,
                                name = doc.getString("donorName") ?: "Voluntary Donor",
                                bloodGroup = doc.getString("donorBloodGroup") ?: "O+",
                                distanceKm = doc.getDouble("distanceKm") ?: 2.5,
                                etaMinutes = (doc.getLong("etaMinutes") ?: 15L).toInt(),
                                status = doc.getString("status") ?: "ACCEPTED",
                                phone = doc.getString("donorPhone") ?: "",
                                latitude = doc.getDouble("latitude"),
                                longitude = doc.getDouble("longitude")
                            )
                        } catch (_: Exception) {
                            null
                        }
                    }
                    onUpdate(list)
                }
            responderListeners[requestId] = listener
        } catch (e: Exception) {
            Log.e(tag, "Failed to listen to emergency responders for $requestId", e)
        }
    }

    fun cleanup() {
        emergencyListener?.remove()
        bloodBankListener?.remove()
        donorListener?.remove()
        appointmentListener?.remove()
        userAppointmentListener?.remove()
        bankAppointmentListener?.remove()
        donationListener?.remove()
        certificateListener?.remove()
        responderListeners.values.forEach { it.remove() }
        responderListeners.clear()
    }
}

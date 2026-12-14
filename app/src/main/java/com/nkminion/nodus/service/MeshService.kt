package com.nkminion.nodus.service

import android.Manifest
import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Base64
import android.util.Log
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.nkminion.nodus.MainActivity
import com.nkminion.nodus.crypto.CryptoManager
import com.nkminion.nodus.crypto.KeyStoreProvider
import com.nkminion.nodus.crypto.SecureKeyStore
import com.nkminion.nodus.dao.MessageDao
import com.nkminion.nodus.dao.NodeDao
import com.nkminion.nodus.data.PayloadType
import com.nkminion.nodus.data.Peer
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.database.NodusDatabase
import com.nkminion.nodus.entity.MessageEntity
import com.nkminion.nodus.entity.NodeEntity
import com.nkminion.nodus.logging.DiagnosticLogger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.milliseconds

class MeshService : Service()
{
	companion object
	{
		var instance: MeshService? = null
			private set

		private val _quitEvents = MutableSharedFlow<Unit>(
			replay = 0,
			extraBufferCapacity = 1,
			onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST
		)
		val quitEvents: SharedFlow<Unit> = _quitEvents.asSharedFlow()

		@Volatile
		var isQuitting: Boolean = false
			private set

		fun resetQuitState()
		{
			isQuitting = false
		}

		private const val MAX_TTL: Byte = 4
		private const val MAX_SEEN_IDS = 1000
		private const val RATE_LIMIT_MS = 500L
		private const val CHAT_BURST_LIMIT = 10
		private const val CHAT_BURST_WINDOW_MS = 1000L
		private const val CONTROL_BURST_LIMIT = 10
		private const val CONTROL_BURST_WINDOW_MS = 1000L
		private const val BEACON_INTERVAL_MS = 15000L
		private const val STALE_PEER_TIMEOUT_MS = 40000L
		private const val MAX_DISPLAY_NAME_LEN = 64
		private const val MAX_DISPLAY_NAME_BYTES = 256
		private const val MAX_TRACKED_PEERS = 50
		private const val MAX_RECONNECT_FAILURES = 2
		private val CONTROL_CHARS = Regex("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]")
		private val CANONICAL_UUID_REGEX = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

		fun isCanonicalUuid(value: String): Boolean = CANONICAL_UUID_REGEX.matches(value)

		fun requiredNearbyPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String>
		{
			val required = mutableListOf(
				Manifest.permission.BLUETOOTH_ADVERTISE,
				Manifest.permission.BLUETOOTH_CONNECT,
				Manifest.permission.BLUETOOTH_SCAN
			)
			if (sdkInt >= Build.VERSION_CODES.TIRAMISU)
			{
				required.add(Manifest.permission.NEARBY_WIFI_DEVICES)
			}
			else
			{
				required.add(Manifest.permission.ACCESS_FINE_LOCATION)
			}
			if (sdkInt >= 37)
			{
				required.add(Manifest.permission.ACCESS_LOCAL_NETWORK)
			}
			return required
		}

		fun hasRequiredMeshPermissions(context: Context): Boolean =
			requiredNearbyPermissions().all {
				ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
			}

		fun sanitizeDisplayName(raw: String): String?
		{
			val cleaned = raw.replace(CONTROL_CHARS, "").trim()
			val end = if (cleaned.length > MAX_DISPLAY_NAME_LEN)
			{
				if (Character.isHighSurrogate(cleaned[MAX_DISPLAY_NAME_LEN - 1]))
				{
					MAX_DISPLAY_NAME_LEN - 1
				}
				else MAX_DISPLAY_NAME_LEN
			}
			else cleaned.length
			return cleaned.substring(0, end).trim().ifBlank { null }
		}
	}
	private val coroutineExceptionHandler = CoroutineExceptionHandler { _, throwable ->
		Log.e("MeshService", "Uncaught coroutine exception: ${throwable.message}", throwable)
		DiagnosticLogger.logError("MESH_COROUTINE", "Uncaught coroutine exception", throwable)
	}
	private val serviceScope = CoroutineScope(Dispatchers.IO + SupervisorJob() + coroutineExceptionHandler)
	private val floodDispatchDispatcher = Dispatchers.IO.limitedParallelism(1)
	private val floodDispatchMutex = Mutex()
	private var beaconJob: Job? = null
	private val secureRandom = SecureRandom()
	private val sentIdentities = ConcurrentHashMap.newKeySet<String>()
	private fun hasSentIdentityTo(endpointId: String): Boolean =
		sentIdentities.contains(endpointId)
	private fun markIdentitySent(endpointId: String)
	{
		sentIdentities.add(endpointId)
	}
	private lateinit var meshTransport: MeshTransport
	private lateinit var sharedPreferences : SharedPreferences
	private lateinit var myUUID : String
	private lateinit var db : NodusDatabase
	private lateinit var nodeDao : NodeDao
	private lateinit var messageDao: MessageDao
	private lateinit var secureKeyStore: KeyStoreProvider
	private val serviceID = "com.nkminion.nodus.MeshService"
	private val discoveredEndpoints = ConcurrentHashMap<String, String>()
	private val initiatingEndpoints = ConcurrentHashMap<String, String>()
	private val connectedEndpoints = ConcurrentHashMap<String, String>()
	private val endpointAuthTokens = ConcurrentHashMap<String, ByteArray>()
	private val authenticatedEndpoints = ConcurrentHashMap.newKeySet<String>()
	private val pendingAuthChallenges = ConcurrentHashMap<String, ByteArray>()
	private val authInProgress = ConcurrentHashMap.newKeySet<String>()
	private val authStateLock = Any()
	private val timestampLock = Any()
	private val sasStateLock = Any()
	private val authTimeoutJobs = ConcurrentHashMap<String, Job>()
	private val pendingFloodQueue = ConcurrentHashMap<String, MutableList<ByteArray>>()
	private val pendingConnections = ConcurrentHashMap.newKeySet<String>()
	private val connectionFailureCounts = ConcurrentHashMap<String, Int>()
	private val reconnectFallbackJobs = ConcurrentHashMap<String, Job>()
	private val peerLastSeen = ConcurrentHashMap<String, Long>()
	private val localKeyPairs = ConcurrentHashMap<String, KeyPair>()
	private val pendingKexInitiations = ConcurrentHashMap.newKeySet<String>()
	private val kexReplyTimeoutJobs = ConcurrentHashMap<String, Job>()
	@Volatile
	private var sasDialogTimeoutJob: Job? = null
	private val activeSasKeyPairs = ConcurrentHashMap<String, KeyPair>()
	private val activeSasEndpoints = ConcurrentHashMap<String, String>()
	private val lastKeyExchangeTime = ConcurrentHashMap<String, Long>()
	private val multiHopLocalKeyPairs = ConcurrentHashMap<String, KeyPair>()
	private val lastMultiHopTimestamp = ConcurrentHashMap<String, Long>()
	private val lastBeaconTimestamp = ConcurrentHashMap<String, Long>()
	private val activeSessionKeys = ConcurrentHashMap<String, ByteArray>()
	private val peerEcdhPublicKeys = ConcurrentHashMap<String, ByteArray>()
	private val pendingMutualVerifications = ConcurrentHashMap<String, Job>()
	private val confirmedSasPeers = ConcurrentHashMap.newKeySet<String>()
	private val pendingPeerIdentities = ConcurrentHashMap<String, Pair<String, String>>()
	private val pendingPeerIdentityKeys = ConcurrentHashMap<String, ByteArray>()
	private val ratchetLocks = ConcurrentHashMap<String, Mutex>()
	private fun ratchetLockFor(peerUuid: String): Mutex = ratchetLocks.computeIfAbsent(peerUuid) { Mutex() }

	private val verifiedNodes = ConcurrentHashMap.newKeySet<String>()

	@Volatile
	private var isForegroundStarted: Boolean = false

	@Volatile
	private var enforceRuntimePermissions: Boolean = true

	private val isAdvertising = AtomicBoolean(false)
	private val isDiscovering = AtomicBoolean(false)

	private val notificationIds = ConcurrentHashMap<String, Int>()
	private val nextNotificationId = AtomicInteger(1000)
	private fun notificationIdFor(key: String): Int =
		notificationIds.computeIfAbsent(key) { nextNotificationId.getAndIncrement() }

	private val seenPacketIds = object : LinkedHashMap<Long, Boolean>(MAX_SEEN_IDS, 0.75f,true)
	{
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Boolean>?): Boolean
		{
			return size > MAX_SEEN_IDS
		}
	}

	private val seenMessageIds = object : LinkedHashMap<String, Boolean>(MAX_SEEN_IDS, 0.75f, true)
	{
		override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean
		{
			return size > MAX_SEEN_IDS
		}
	}

	private val lastInboundBeaconTime = ConcurrentHashMap<String, Long>()
	private val inboundChatTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()
	private val inboundControlTimestamps = ConcurrentHashMap<String, ArrayDeque<Long>>()
	private val lastMutualReqTimestamp = ConcurrentHashMap<String, Long>()
	private val lastMutualRespTimestamp = ConcurrentHashMap<String, Long>()
	private val lastOutboundFloodTime = AtomicLong(0L)
	private val lastSentBeaconTimestamp = AtomicLong(0L)
	private val displayNameLock = Any()
	private var verifiedNodesObserverJob: Job? = null
	private var foregroundCountObserverJob: Job? = null

	@Volatile
	var currentSessionDisplayName: String = "Node"
		set(value) {
			field = sanitizeDisplayName(value) ?: "Node"
		}
	private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
		if (key == "NodusDisplayName")
		{
			updateSessionDisplayName(prefs.getString("NodusDisplayName", null) ?: "Node")
		}
	}

	fun updateSessionDisplayName(newName: String)
	{
		val sanitized = sanitizeDisplayName(newName) ?: "Node"
		val changed: Boolean
		synchronized(displayNameLock) {
			changed = currentSessionDisplayName != sanitized
			if (changed)
			{
				currentSessionDisplayName = sanitized
			}
		}
		if (changed && !isQuitting && ::meshTransport.isInitialized && ::secureKeyStore.isInitialized)
		{
			serviceScope.launch {
				broadcastPresenceBeaconNow()
			}
		}
	}
	private fun removePeerIfUnreferencedLocked(uuid: String)
	{
		val hasOtherRef = connectedEndpoints.containsValue(uuid) ||
			initiatingEndpoints.containsValue(uuid) ||
			discoveredEndpoints.containsValue(uuid)
		val lastBeacon = peerLastSeen[uuid]
		val hasFreshBeacon = lastBeacon != null && (System.currentTimeMillis() - lastBeacon) <= stalePeerTimeoutMs
		if (!hasOtherRef && !hasFreshBeacon)
		{
			peerLastSeen.remove(uuid)
			PeerRepository.removePeerByUUID(uuid)
		}
	}

	private fun evictDeadDiscoveredEndpointLocked(endpointId: String)
	{
		reconnectFallbackJobs.remove(endpointId)?.cancel()
		connectionFailureCounts.remove(endpointId)
		discoveredEndpoints.remove(endpointId)?.let(::removePeerIfUnreferencedLocked)
	}

	private fun handleConnectionAttemptFailure(endpointId: String, statusCode: Int?)
	{
		synchronized(authStateLock) {
			pendingConnections.remove(endpointId)
			if (statusCode == ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT) return
			if (!discoveredEndpoints.containsKey(endpointId)) return
			if (statusCode == ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN)
			{
				evictDeadDiscoveredEndpointLocked(endpointId)
				return
			}
			val failures = (connectionFailureCounts[endpointId] ?: 0) + 1
			if (failures >= MAX_RECONNECT_FAILURES)
			{
				evictDeadDiscoveredEndpointLocked(endpointId)
			}
			else
			{
				connectionFailureCounts[endpointId] = failures
			}
		}
	}

	private fun tryRequestConnection(endpointId: String, peerUuid: String)
	{
		if (isQuitting || !::meshTransport.isInitialized) return
		if (peerUuid == myUUID || !isCanonicalUuid(peerUuid)) return
		val shouldRequest = synchronized(authStateLock) {
			!isQuitting &&
				peerUuid !in connectedEndpoints.values &&
				peerUuid !in initiatingEndpoints.values &&
				pendingConnections.add(endpointId)
		}
		if (!shouldRequest) return
		meshTransport.requestConnection(
			myUUID,
			endpointId,
			connectionLifecycleCallback
		).addOnFailureListener { e ->
			val statusCode = (e as? ApiException)?.statusCode
			handleConnectionAttemptFailure(endpointId, statusCode)
			DiagnosticLogger.logError(
				"MESH_CONNECTION",
				"requestConnection failed (statusCode=${statusCode ?: "unknown"})",
				e
			)
			Log.e("MeshService", "requestConnection failed for $endpointId: ${e.message}")
		}
	}

	private val endpointDiscoveryCallback = object : EndpointDiscoveryCallback()
	{
		override fun onEndpointFound(endpointId:String, info: DiscoveredEndpointInfo)
		{
			val peerUUID = info.endpointName
			if (isQuitting || peerUUID == myUUID || !isCanonicalUuid(peerUUID)) return
			synchronized(authStateLock) {
				if (isQuitting) return
				connectionFailureCounts.remove(endpointId)
				discoveredEndpoints[endpointId] = peerUUID
			}

			serviceScope.launch {
				val savedNode = nodeDao.getNodeById(peerUUID)
				synchronized(authStateLock) {
					if (!discoveredEndpoints.containsKey(endpointId) && !connectedEndpoints.containsKey(endpointId)) return@synchronized
					upsertDirectPeerLocked(peerUUID, savedNode)
				}

				if (savedNode != null)
				{
					nodeDao.updateLastSeen(peerUUID)
				}
			}

			if (myUUID < peerUUID)
			{
				tryRequestConnection(endpointId, peerUUID)
			}
			else
			{
				reconnectFallbackJobs.remove(endpointId)?.cancel()
				reconnectFallbackJobs[endpointId] = serviceScope.launch {
					val selfJob = coroutineContext[Job]
					try
					{
						delay(reconnectFallbackDelayMs.milliseconds)
						val shouldFallbackConnect = synchronized(authStateLock) {
							!isQuitting &&
								discoveredEndpoints[endpointId] == peerUUID &&
								peerUUID !in connectedEndpoints.values &&
								peerUUID !in initiatingEndpoints.values
						}
						if (shouldFallbackConnect)
						{
							tryRequestConnection(endpointId, peerUUID)
						}
					}
					finally
					{
						if (selfJob != null) reconnectFallbackJobs.remove(endpointId, selfJob)
					}
				}
			}
			Log.d("MeshService", "Endpoint found: $endpointId (${peerUUID})")
		}

		override fun onEndpointLost(endpointId: String)
		{
			Log.d("MeshService", "Endpoint lost: $endpointId")
			synchronized(authStateLock) {
				pendingConnections.remove(endpointId)
				evictDeadDiscoveredEndpointLocked(endpointId)
			}
		}
	}

	private val connectionLifecycleCallback = object : ConnectionLifecycleCallback()
	{
		override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
			val remoteUuid = info.endpointName
			val isValidUuid = isCanonicalUuid(remoteUuid)
			val hasDuplicateEndpoint =
				connectedEndpoints.any { (ep, uuid) -> ep != endpointId && uuid == remoteUuid && ep in authenticatedEndpoints } ||
				initiatingEndpoints.any { (ep, uuid) -> ep != endpointId && uuid == remoteUuid }
			if (!isValidUuid || remoteUuid == myUUID || hasDuplicateEndpoint)
			{
				Log.w("MeshService", "Rejected invalid or duplicate connection from $remoteUuid ($endpointId)")
				meshTransport.rejectConnection(endpointId)
				return
			}
			initiatingEndpoints[endpointId] = remoteUuid
			endpointAuthTokens[endpointId] = info.rawAuthenticationToken
			Log.d("MeshService", "Connection initiated from: $remoteUuid")
			meshTransport.acceptConnection(endpointId, payloadCallback)
		}

		override fun onConnectionResult(endpointId: String, result: ConnectionResolution)
		{
			reconnectFallbackJobs.remove(endpointId)?.cancel()
			val remoteUuid = initiatingEndpoints.remove(endpointId) ?: discoveredEndpoints[endpointId]
			if (result.status.isSuccess && remoteUuid != null)
			{
				synchronized(authStateLock) {
					pendingConnections.remove(endpointId)
					connectionFailureCounts.remove(endpointId)
					connectedEndpoints[endpointId] = remoteUuid
					if (remoteUuid in verifiedNodes)
					{
						authInProgress.add(endpointId)
					}
				}
				serviceScope.launch {
					val savedNode = nodeDao.getNodeById(remoteUuid)
					val isVerified = savedNode?.trustStatus == "VerifiedSAS" || savedNode?.trustStatus == "VerifiedMutual"
					if (connectedEndpoints[endpointId] != remoteUuid)
					{
						synchronized(authStateLock) {
							authInProgress.remove(endpointId)
							pendingFloodQueue.remove(endpointId)
						}
						return@launch
					}
					synchronized(authStateLock) {
						if (connectedEndpoints[endpointId] != remoteUuid) return@synchronized
						upsertDirectPeerLocked(remoteUuid, savedNode)
					}
					if (isVerified)
					{
						verifiedNodes.add(remoteUuid)
						sendAuthChallenge(endpointId)
					}
					else
					{
						synchronized(authStateLock) {
							authInProgress.remove(endpointId)
							pendingFloodQueue.remove(endpointId)
						}
					}
				}
				Log.d("MeshService", "Connected successfully to: $endpointId")
			}
			else
			{
				connectedEndpoints.remove(endpointId)
				endpointAuthTokens.remove(endpointId)
				handleConnectionAttemptFailure(
					endpointId = endpointId,
					statusCode = if (result.status.isSuccess) null else result.status.statusCode
				)
				DiagnosticLogger.logError(
					"MESH_CONNECTION",
					"onConnectionResult failed (statusCode=${result.status.statusCode}, hasRemoteUuid=${remoteUuid != null})"
				)
				Log.e("MeshService", "Connection failed with status: ${result.status.statusCode}")
			}
		}

		override fun onDisconnected(endpointId: String)
		{
			Log.d("MeshService", "Disconnected from: $endpointId")
			endpointAuthTokens.remove(endpointId)
			lastInboundBeaconTime.remove(endpointId)
			inboundChatTimestamps.remove(endpointId)
			inboundControlTimestamps.remove(endpointId)
			var disconnectedUuid: String? = null
			var remainingConnected = 0
			synchronized(authStateLock) {
				reconnectFallbackJobs.remove(endpointId)?.cancel()
				pendingConnections.remove(endpointId)
				initiatingEndpoints.remove(endpointId)
				connectionFailureCounts.remove(endpointId)
				val wasAuthenticated = authenticatedEndpoints.remove(endpointId)
				pendingAuthChallenges.remove(endpointId)
				authTimeoutJobs.remove(endpointId)?.cancel()
				authInProgress.remove(endpointId)
				pendingFloodQueue.remove(endpointId)
				val discoveredUuid = discoveredEndpoints.remove(endpointId)
				val uuid = connectedEndpoints.remove(endpointId) ?: discoveredUuid
				remainingConnected = connectedEndpoints.size
				disconnectedUuid = uuid
				uuid?.let { u ->
					if (wasAuthenticated)
					{
						peerLastSeen.remove(u)
					}
					removePeerIfUnreferencedLocked(u)
				}
			}
			DiagnosticLogger.logEvent(
				"MESH_DISCONNECT",
				"Endpoint disconnected (remainingConnected=$remainingConnected)"
			)
			synchronized(sasStateLock) {
				clearLocalKexStateLocked(endpointId)
				lastKeyExchangeTime.remove(endpointId)
				sentIdentities.remove(endpointId)
				if (PeerRepository.activeSasVerification.value?.endpointId == endpointId)
				{
					sasDialogTimeoutJob?.cancel()
					sasDialogTimeoutJob = null
					PeerRepository.clearSasVerification()
				}
				disconnectedUuid?.let { u ->
					if (activeSasEndpoints.remove(u, endpointId) || !connectedEndpoints.containsValue(u))
					{
						activeSessionKeys.remove(u)
						activeSasKeyPairs.remove(u)
						peerEcdhPublicKeys.remove(u)
						confirmedSasPeers.remove(u)
						pendingPeerIdentities.remove(u)
						pendingPeerIdentityKeys.remove(u)
					}
				}
			}
		}
	}

	private val payloadCallback = object : PayloadCallback()
	{
		override fun onPayloadReceived(endpointId: String, payload: Payload)
		{
			val bytes = payload.asBytes() ?: return
			if (bytes.isEmpty())
			{
				return
			}

			val type = PayloadType.fromByte(bytes[0]) ?: return
			val body = bytes.copyOfRange(1, bytes.size)

			when (type) {
				PayloadType.KeyExchange -> {
					val peerUUID = connectedEndpoints[endpointId] ?: return
					val parsed = try
					{
						if (body.size < 7) return
						val buf = ByteBuffer.wrap(body)
						val replyByte = buf.get()
						if (replyByte != 0.toByte() && replyByte != 1.toByte()) return
						val reply = replyByte == 1.toByte()
						val ephLen = buf.short.toInt() and 0xFFFF
						if (buf.remaining() < ephLen + 2) return
						val eph = ByteArray(ephLen).also { buf.get(it) }
						val idLen = buf.short.toInt() and 0xFFFF
						if (buf.remaining() < idLen + 2) return
						val idPub = ByteArray(idLen).also { buf.get(it) }
						val sigLen = buf.short.toInt() and 0xFFFF
						if (buf.remaining() < sigLen) return
						val sig = ByteArray(sigLen).also { buf.get(it) }
						if (buf.hasRemaining()) return
						arrayOf(reply, eph, idPub, sig)
					}
					catch (_: BufferUnderflowException)
					{
						Log.w("MeshService", "Malformed KeyExchange dropped")
						return
					}

					val isReply = parsed[0] as Boolean
					val peerPubBytes = parsed[1] as ByteArray
					val peerIdPubBytes = parsed[2] as ByteArray
					val sigBytes = parsed[3] as ByteArray

					val replyByte: Byte = if (isReply) 1 else 0
					val signedData = "NODUS_KEX_V1:$peerUUID:$myUUID:".toByteArray(Charsets.UTF_8) +
						byteArrayOf(replyByte) + peerPubBytes
					if (!CryptoManager.verifySignature(peerIdPubBytes, signedData, sigBytes))
					{
						Log.w("MeshService", "Invalid KeyExchange identity signature from $peerUUID")
						return
					}
					serviceScope.launch {
						val existingNode = nodeDao.getNodeById(peerUUID)
						val alreadyVerified = existingNode?.trustStatus == "VerifiedSAS" || existingNode?.trustStatus == "VerifiedMutual"
						var existingLocalPair: KeyPair? = null
						val canProceed = synchronized(sasStateLock) {
							if (alreadyVerified || (isReply && peerUUID in confirmedSasPeers))
							{
								if (isReply)
								{
									clearLocalKexStateLocked(endpointId)
								}
								Log.w("MeshService", "Rejected KeyExchange for already verified peer $peerUUID")
								return@synchronized false
							}
							if (!isReply)
							{
								if (PeerRepository.activeSasVerification.value != null)
								{
									Log.w("MeshService", "Ignored unsolicited KeyExchange while SAS dialog is active")
									return@synchronized false
								}
								if (localKeyPairs.containsKey(endpointId) || endpointId in pendingKexInitiations)
								{
									if (myUUID < peerUUID) return@synchronized false
									clearLocalKexStateLocked(endpointId)
								}
								val now = System.currentTimeMillis()
								val lastKex = lastKeyExchangeTime[endpointId] ?: 0L
								if (now - lastKex < unsolicitedKexCooldownMs)
								{
									Log.w("MeshService", "Rate-limited unsolicited KeyExchange from $peerUUID")
									return@synchronized false
								}
								lastKeyExchangeTime[endpointId] = now
								true
							}
							else
							{
								if (PeerRepository.activeSasVerification.value != null)
								{
									clearLocalKexStateLocked(endpointId)
									return@synchronized false
								}
								existingLocalPair = localKeyPairs[endpointId]
								existingLocalPair != null
							}
						}
						if (!canProceed) return@launch

						val myIdentityPub = secureKeyStore.getMyIdentityPublicKeyBytes()
						if (myIdentityPub.isEmpty())
						{
							if (isReply)
							{
								synchronized(sasStateLock) {
									existingLocalPair?.let { clearLocalKexPairLocked(endpointId, it) }
								}
							}
							return@launch
						}
						val myKeyPair = if (!isReply) {
							CryptoManager.generateEcKeyPair()
						}
						else
						{
							existingLocalPair ?: return@launch
						}
						val responsePacket = if (!isReply) {
							buildKeyExchangePacket(
								isReply = true,
								peerUuid = peerUUID,
								ephPubBytes = myKeyPair.public.encoded
							) ?: return@launch
						}
						else null

						val sessionKey = try
						{
							CryptoManager.deriveSharedSecret(myKeyPair.private, peerPubBytes)
						}
						catch (e: Exception)
						{
							if (isReply)
							{
								synchronized(sasStateLock) {
									clearLocalKexPairLocked(endpointId, myKeyPair)
								}
							}
							Log.w("MeshService", "Invalid KeyExchange public key from $peerUUID: ${e.message}")
							return@launch
						}

						val sasCode = CryptoManager.generateSasCode(
							myPubKey = myKeyPair.public.encoded,
							peerPubKey = peerPubBytes,
							myIdentityPub = myIdentityPub,
							peerIdentityPub = peerIdPubBytes,
							sharedSecret = sessionKey
						)

						val dialogTimeoutJob = synchronized(sasStateLock) {
							if (connectedEndpoints[endpointId] != peerUUID ||
								(isReply && peerUUID in confirmedSasPeers) ||
								PeerRepository.activeSasVerification.value != null
							)
							{
								if (isReply)
								{
									clearLocalKexPairLocked(endpointId, myKeyPair)
								}
								return@synchronized null
							}
							if (isReply)
							{
								if (!clearLocalKexPairLocked(endpointId, myKeyPair)) return@synchronized null
							}
							else if (localKeyPairs.containsKey(endpointId) || endpointId in pendingKexInitiations)
							{
								if (myUUID < peerUUID) return@synchronized null
								clearLocalKexStateLocked(endpointId)
							}
							confirmedSasPeers.remove(peerUUID)
							pendingPeerIdentities.remove(peerUUID)
							pendingPeerIdentityKeys.remove(peerUUID)
							sentIdentities.remove(endpointId)
							activeSasEndpoints[peerUUID] = endpointId
							activeSasKeyPairs[peerUUID] = myKeyPair
							activeSessionKeys[peerUUID] = sessionKey
							pendingPeerIdentityKeys[peerUUID] = peerIdPubBytes
							peerEcdhPublicKeys[peerUUID] = peerPubBytes
							PeerRepository.showSASVerification(peerUUID, endpointId, sasCode)
							scheduleSasDialogTimeoutLocked(peerUUID, endpointId)
						} ?: return@launch
						dialogTimeoutJob.start()
						if (responsePacket != null)
						{
							meshTransport.sendPayload(endpointId, Payload.fromBytes(responsePacket))
						}
						Log.d("MeshService", "SAS generated for $peerUUID")
					}
				}
				PayloadType.ChatAck -> {
					Log.d("MeshService", "Received ACK from $endpointId")
				}
				PayloadType.VerifyChallenge -> {
					val peerUUID = connectedEndpoints[endpointId] ?: return
					if (body.size != 32) return
					val linkToken = endpointAuthTokens[endpointId] ?: return
					serviceScope.launch {
						val isTrusted = peerUUID in verifiedNodes || nodeDao.getNodeById(peerUUID)?.let {
							it.trustStatus == "VerifiedSAS" || it.trustStatus == "VerifiedMutual"
						} == true
						if (!isTrusted) return@launch
						verifiedNodes.add(peerUUID)
						val nameField = encodeBoundedDisplayName(currentSessionDisplayName)
						val sig = secureKeyStore.signData(
							"NODUS_AUTH_V1:$myUUID:$peerUUID:".toByteArray(Charsets.UTF_8) + linkToken + body + nameField
						)
						if (sig.isEmpty()) return@launch
						val response = ByteBuffer.allocate(1 + nameField.size + sig.size).apply {
							put(PayloadType.VerifyResponse.code)
							put(nameField)
							put(sig)
						}.array()
						meshTransport.sendPayload(endpointId, Payload.fromBytes(response))
					}
				}
				PayloadType.VerifyResponse -> {
					val peerUUID = connectedEndpoints[endpointId] ?: return
					val parsed = parseDisplayNameAndSignature(ByteBuffer.wrap(body)) ?: run {
						Log.w("MeshService", "Malformed VerifyResponse dropped")
						return
					}
					val nonce = pendingAuthChallenges.remove(endpointId) ?: return
					val linkToken = endpointAuthTokens[endpointId] ?: return
					serviceScope.launch {
						try
						{
							val node = nodeDao.getNodeById(peerUUID)
							val isTrusted = node?.trustStatus == "VerifiedSAS" || node?.trustStatus == "VerifiedMutual"
							val pubKeyB64 = node?.publicKey
							if (!isTrusted || pubKeyB64 == null) return@launch
							val pubKeyBytes = Base64.decode(pubKeyB64, Base64.NO_WRAP)
							val signedData = "NODUS_AUTH_V1:$peerUUID:$myUUID:".toByteArray(Charsets.UTF_8) +
								linkToken + nonce + parsed.lengthPrefixedNameBytes
							if (CryptoManager.verifySignature(pubKeyBytes, signedData, parsed.signatureBytes))
							{
								val authenticated = synchronized(authStateLock) {
									if (connectedEndpoints[endpointId] != peerUUID) return@synchronized false
									authTimeoutJobs.remove(endpointId)?.cancel()
									authenticatedEndpoints.add(endpointId)
									verifiedNodes.add(peerUUID)
									authInProgress.remove(endpointId)
									val snapshot = pendingFloodQueue.remove(endpointId)?.toList().orEmpty()
									snapshot.sortedBy { queuedBody ->
										when {
											queuedBody.size > 9 && PayloadType.fromByte(queuedBody[9]) == PayloadType.MutualVerifyResponse -> 0
											queuedBody.size > 9 && PayloadType.fromByte(queuedBody[9]) == PayloadType.MultiHopKeyExchange -> 1
											else -> 2
										}
									}.forEach { queuedBody ->
										handleFloodEnvelope(endpointId, queuedBody, bypassRateLimit = true)
									}
									true
								}
								if (authenticated)
								{
									Log.d("MeshService", "Authenticated verified neighbor $peerUUID ($endpointId)")
									syncVerifiedPeerDisplayName(peerUUID, parsed.rawName)
									PeerRepository.setPeerVerified(peerUUID, true)
								}
							}
							else
							{
								Log.w("MeshService", "Auth challenge failed for $peerUUID ($endpointId)")
								synchronized(authStateLock) {
									authInProgress.remove(endpointId)
									pendingFloodQueue.remove(endpointId)
								}
								meshTransport.disconnectFromEndpoint(endpointId)
							}
						}
						finally
						{
							synchronized(authStateLock) {
								authInProgress.remove(endpointId)
							}
						}
					}
				}
				PayloadType.IdentityAnnounce -> {
					val peerUUID = connectedEndpoints[endpointId] ?: return
					val (sessionKey, expectedIdPub) = synchronized(sasStateLock) {
						if (activeSasEndpoints[peerUUID] != endpointId) return
						val sk = activeSessionKeys[peerUUID] ?: return
						val idPub = pendingPeerIdentityKeys[peerUUID] ?: return
						sk to idPub
					}
					if (body.size < 36) return // 2B keyLen + 2B nameLen + 32B HMAC

					val bodyWithoutMac = body.copyOfRange(0, body.size - 32)
					val receivedMac = body.copyOfRange(body.size - 32, body.size)
					if (!CryptoManager.verifySessionMac(sessionKey, bodyWithoutMac, receivedMac))
					{
						Log.w("MeshService", "Invalid IdentityAnnounce MAC from $peerUUID")
						return
					}

					val (peerIdentityPublicKey, peerName) = try
					{
						val buffer = ByteBuffer.wrap(bodyWithoutMac)
						val publicKeyLen = buffer.short.toInt() and 0xFFFF
						if (buffer.remaining() < publicKeyLen + 2) return
						val keyBytes = ByteArray(publicKeyLen).also { buffer.get(it) }
						val nameLen = buffer.short.toInt() and 0xFFFF
						if (buffer.remaining() < nameLen) return
						val nameBytes = ByteArray(nameLen).also { buffer.get(it) }
						if (buffer.hasRemaining()) return
						keyBytes to String(nameBytes, Charsets.UTF_8)
					}
					catch (_: BufferUnderflowException)
					{
						Log.w("MeshService", "Malformed IdentityAnnounce dropped")
						return
					}

					if (!MessageDigest.isEqual(peerIdentityPublicKey, expectedIdPub))
					{
						Log.w("MeshService", "IdentityAnnounce key mismatch for $peerUUID")
						return
					}

					val publicKeyBase64 = Base64.encodeToString(
						peerIdentityPublicKey,
						Base64.NO_WRAP
					)
					val safePeerName = sanitizeDisplayName(peerName) ?: "Node-${peerUUID.take(5)}"
					var shouldSendIdentity = false
					var shouldComplete = false
					synchronized(sasStateLock) {
						if (activeSessionKeys[peerUUID] !== sessionKey || activeSasEndpoints[peerUUID] != endpointId)
						{
							return
						}
						pendingPeerIdentities[peerUUID] = safePeerName to publicKeyBase64
						if (peerUUID in confirmedSasPeers)
						{
							if (!hasSentIdentityTo(endpointId))
							{
								markIdentitySent(endpointId)
								shouldSendIdentity = true
							}
							shouldComplete = true
						}
					}

					if (shouldSendIdentity)
					{
						val idPacket = buildIdentityPacket(sessionKey)
						if (idPacket == null)
						{
							synchronized(sasStateLock) {
								if (activeSessionKeys[peerUUID] === sessionKey && activeSasEndpoints[peerUUID] == endpointId)
								{
									sentIdentities.remove(endpointId)
								}
							}
							return
						}
						meshTransport.sendPayload(endpointId, Payload.fromBytes(idPacket))
					}
					if (shouldComplete)
					{
						completeSasVerification(peerUUID, endpointId)
					}

					Log.d("MeshService", "Received identity announce from $peerUUID ($peerName)")
				}

				PayloadType.FloodEnvelope -> {
					handleFloodEnvelope(endpointId, body)
				}
				else -> Unit
			}
		}

		override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate)
		{
			// Track transfer progress
		}
	}

	private fun buildKeyExchangePacket(isReply: Boolean, peerUuid: String, ephPubBytes: ByteArray): ByteArray?
	{
		val idPubBytes = secureKeyStore.getMyIdentityPublicKeyBytes()
		if (idPubBytes.isEmpty()) return null
		val replyByte: Byte = if (isReply) 1 else 0
		val sig = secureKeyStore.signData(
			"NODUS_KEX_V1:$myUUID:$peerUuid:".toByteArray(Charsets.UTF_8) + byteArrayOf(replyByte) + ephPubBytes
		)
		if (sig.isEmpty()) return null
		val buffer = ByteBuffer.allocate(1 + 1 + 2 + ephPubBytes.size + 2 + idPubBytes.size + 2 + sig.size)
		buffer.put(PayloadType.KeyExchange.code)
		buffer.put(replyByte)
		buffer.putShort(ephPubBytes.size.toShort())
		buffer.put(ephPubBytes)
		buffer.putShort(idPubBytes.size.toShort())
		buffer.put(idPubBytes)
		buffer.putShort(sig.size.toShort())
		buffer.put(sig)
		return buffer.array()
	}
	private fun buildIdentityPacket(sessionKey: ByteArray): ByteArray?
	{
		val publicKeyBytes = secureKeyStore.getMyIdentityPublicKeyBytes()
		if (publicKeyBytes.isEmpty()) return null
		val nameBytes = currentSessionDisplayName.toByteArray(Charsets.UTF_8)

		val body = ByteBuffer.allocate(2 + publicKeyBytes.size + 2 + nameBytes.size).apply {
			putShort(publicKeyBytes.size.toShort())
			put(publicKeyBytes)
			putShort(nameBytes.size.toShort())
			put(nameBytes)
		}.array()
		val mac = CryptoManager.computeSessionMac(sessionKey, body)

		return byteArrayOf(PayloadType.IdentityAnnounce.code) + body + mac
	}

	fun getOrCreateUUID() : String
	{
		val existingUUID = sharedPreferences.getString("NodusUUID",null)

		if (existingUUID == null)
		{
			val newUUID = UUID.randomUUID().toString()
			sharedPreferences.edit { putString("NodusUUID", newUUID) }
			return newUUID
		}
		return existingUUID
	}

	override fun onBind(intent: Intent?): IBinder? {
		return null
	}

	override fun onCreate() {
		super.onCreate()
		DiagnosticLogger.init(applicationContext)
		instance = this

		// Notification Channel Setup
		val notifChannel = NotificationChannel(
			"NodusMeshChannelID",
			"NodusMeshChannel",
			NotificationManager.IMPORTANCE_LOW
		)
		val msgChannel = NotificationChannel(
			"NodusMessagesChannelID",
			"Incoming Messages",
			NotificationManager.IMPORTANCE_HIGH
		)
		val manager = getSystemService(NotificationManager::class.java)
		manager.createNotificationChannel(notifChannel)
		manager.createNotificationChannel(msgChannel)

		// Nearby Connections Setup
		meshTransport = NearbyMeshTransport(Nearby.getConnectionsClient(this))

		// Shared Preferences
		sharedPreferences = getSharedPreferences("NodusPreferences", MODE_PRIVATE)
		sharedPreferences.registerOnSharedPreferenceChangeListener(prefsListener)

		// Fetch UUID
		myUUID = getOrCreateUUID()
		currentSessionDisplayName = sharedPreferences.getString("NodusDisplayName", null) ?: "Node"

		db = NodusDatabase.getDBInstance(this)

		nodeDao = db.nodeDao()
		messageDao = db.messageDao()

		// Keys
		secureKeyStore = SecureKeyStore(this)

		ensureServiceObserversStarted()
	}

	private fun ensureServiceObserversStarted()
	{
		if (verifiedNodesObserverJob?.isActive != true && ::nodeDao.isInitialized)
		{
			verifiedNodesObserverJob = serviceScope.launch {
				nodeDao.getVerifiedNodes().collect { nodes ->
					val fresh = nodes.map { it.nodeId }.toSet()
					verifiedNodes.retainAll(fresh)
					verifiedNodes.addAll(fresh)
				}
			}
		}
		if (foregroundCountObserverJob?.isActive != true)
		{
			foregroundCountObserverJob = serviceScope.launch {
				PeerRepository.peers.collect { currentPeers ->
					if (isForegroundStarted)
					{
						updateForegroundNodeCount(currentPeers.size)
					}
				}
			}
		}
	}

	@VisibleForTesting
	internal fun initForTest(
		uuid: String,
		displayName: String,
		transport: MeshTransport,
		nodeDao: NodeDao,
		messageDao: MessageDao,
		keyStore: KeyStoreProvider,
		enforcePermissions: Boolean = false
	)
	{
		enforceRuntimePermissions = enforcePermissions
		myUUID = uuid
		currentSessionDisplayName = displayName
		meshTransport = transport
		this.nodeDao = nodeDao
		this.messageDao = messageDao
		this.secureKeyStore = keyStore
		ensureServiceObserversStarted()
	}

	@Volatile
	@VisibleForTesting
	internal var kexReplyTimeoutMs: Long = 10_000L

	@Volatile
	@VisibleForTesting
	internal var sasDialogTimeoutMs: Long = 45_000L

	@Volatile
	@VisibleForTesting
	internal var authChallengeTimeoutMs: Long = 5_000L

	@Volatile
	@VisibleForTesting
	internal var mutualVerifyFallbackMs: Long = 4_000L

	@Volatile
	@VisibleForTesting
	internal var unsolicitedKexCooldownMs: Long = 2_000L

	@Volatile
	@VisibleForTesting
	internal var beaconIntervalMs: Long = BEACON_INTERVAL_MS

	@Volatile
	@VisibleForTesting
	internal var stalePeerTimeoutMs: Long = STALE_PEER_TIMEOUT_MS

	@Volatile
	@VisibleForTesting
	internal var reconnectFallbackDelayMs: Long = 2_500L

	@VisibleForTesting
	internal fun activeLocalKeyPairCount(): Int = synchronized(sasStateLock) { localKeyPairs.size }

	@VisibleForTesting
	internal fun hasActiveSessionKey(uuid: String): Boolean = synchronized(sasStateLock) {
		activeSessionKeys.containsKey(uuid)
	}

	@VisibleForTesting
	internal fun hasPendingPeerIdentity(uuid: String): Boolean = synchronized(sasStateLock) {
		pendingPeerIdentities.containsKey(uuid)
	}

	@VisibleForTesting
	internal fun isEndpointAuthenticated(endpointId: String): Boolean = endpointId in authenticatedEndpoints

	@VisibleForTesting
	internal fun isAuthInProgress(endpointId: String): Boolean = endpointId in authInProgress

	@VisibleForTesting
	internal fun pendingFloodQueueSize(endpointId: String): Int = synchronized(authStateLock) {
		pendingFloodQueue[endpointId]?.size ?: 0
	}

	@VisibleForTesting
	internal fun trackedPeerCount(): Int = peerLastSeen.size

	@VisibleForTesting
	internal fun discoveredEndpointCount(): Int = synchronized(authStateLock) { discoveredEndpoints.size }

	@VisibleForTesting
	internal fun initiatingEndpointCount(): Int = synchronized(authStateLock) { initiatingEndpoints.size }

	@VisibleForTesting
	internal fun pendingConnectionCount(): Int = synchronized(authStateLock) { pendingConnections.size }

	@VisibleForTesting
	internal fun authenticatedEndpointCount(): Int = synchronized(authStateLock) { authenticatedEndpoints.size }

	@VisibleForTesting
	internal fun restartPresenceBeaconLoopForTest() = startPresenceBeaconLoop()

	@VisibleForTesting
	internal fun isNodeVerified(uuid: String): Boolean = uuid in verifiedNodes

	@VisibleForTesting
	internal fun connectedEndpointFor(uuid: String): String? =
		connectedEndpoints.entries.firstOrNull { it.value == uuid }?.key

	private fun stopMeshAndCancelJobs()
	{
		beaconJob?.cancel()
		beaconJob = null
		verifiedNodesObserverJob?.cancel()
		verifiedNodesObserverJob = null
		foregroundCountObserverJob?.cancel()
		foregroundCountObserverJob = null
		synchronized(authStateLock) {
			reconnectFallbackJobs.values.forEach { it.cancel() }
			reconnectFallbackJobs.clear()
			authTimeoutJobs.values.forEach { it.cancel() }
			authTimeoutJobs.clear()
			discoveredEndpoints.clear()
			initiatingEndpoints.clear()
			connectedEndpoints.clear()
			endpointAuthTokens.clear()
			authenticatedEndpoints.clear()
			pendingAuthChallenges.clear()
			authInProgress.clear()
			pendingFloodQueue.clear()
			pendingConnections.clear()
			connectionFailureCounts.clear()
			peerLastSeen.clear()
		}
		synchronized(sasStateLock) {
			pendingMutualVerifications.values.forEach { it.cancel() }
			pendingMutualVerifications.clear()
			kexReplyTimeoutJobs.values.forEach { it.cancel() }
			kexReplyTimeoutJobs.clear()
			sasDialogTimeoutJob?.cancel()
			sasDialogTimeoutJob = null
			pendingKexInitiations.clear()
			localKeyPairs.clear()
			activeSasEndpoints.clear()
			activeSasKeyPairs.clear()
			activeSessionKeys.clear()
			peerEcdhPublicKeys.clear()
			confirmedSasPeers.clear()
			pendingPeerIdentities.clear()
			pendingPeerIdentityKeys.clear()
			sentIdentities.clear()
		}
		isAdvertising.set(false)
		isDiscovering.set(false)
		serviceScope.coroutineContext.cancelChildren()
		if (::meshTransport.isInitialized)
		{
			meshTransport.stopAdvertising()
			meshTransport.stopDiscovery()
			meshTransport.stopAllEndpoints()
		}
		PeerRepository.clearAll()
	}

	override fun onDestroy() {
		super.onDestroy()
		if (!isQuitting)
		{
			DiagnosticLogger.logEvent("APP_CLOSE", "reason=SERVICE_DESTROY")
		}
		if (::sharedPreferences.isInitialized)
		{
			sharedPreferences.unregisterOnSharedPreferenceChangeListener(prefsListener)
		}
		stopMeshAndCancelJobs()
		serviceScope.cancel()
		instance = null
	}

	override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int
	{
		if (intent?.action == "ACTION_STOP_SERVICE")
		{
			isQuitting = true
			isForegroundStarted = false
			DiagnosticLogger.logEvent("APP_CLOSE", "reason=QUIT_ACTION")
			stopForeground(STOP_FOREGROUND_REMOVE)
			stopMeshAndCancelJobs()
			_quitEvents.tryEmit(Unit)
			stopSelf()
			return START_NOT_STICKY
		}

		isQuitting = false
		ensureServiceObserversStarted()

		try
		{
			ServiceCompat.startForeground(
				this,
				100,
				buildForegroundNotification(PeerRepository.peers.value.size),
				ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
			)
		}
		catch (e: ForegroundServiceStartNotAllowedException)
		{
			Log.e("MeshService", "Foreground service start not allowed: ${e.message}")
			DiagnosticLogger.logError(
				"MESH_SERVICE",
				"ForegroundServiceStartNotAllowedException on startForeground",
				e
			)
			stopSelf()
			return START_NOT_STICKY
		}
		catch (e: SecurityException)
		{
			Log.e("MeshService", "Missing FGS/connected-device permission: ${e.message}")
			DiagnosticLogger.logError("MESH_SERVICE", "SecurityException on startForeground", e)
			stopSelf()
			return START_NOT_STICKY
		}
		isForegroundStarted = true

		startMesh()

		return START_STICKY
	}

	private fun buildForegroundNotification(connectedCount: Int) = run {
		val stopIntent = Intent(this, MeshService::class.java).apply {
			action = "ACTION_STOP_SERVICE"
		}
		val pendingIntent = PendingIntent.getService(
			this,
			0,
			stopIntent,
			PendingIntent.FLAG_IMMUTABLE
		)
		val openAppIntent = PendingIntent.getActivity(
			this,
			1,
			Intent(this, MainActivity::class.java).apply {
				flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
			},
			PendingIntent.FLAG_IMMUTABLE
		)
		val nodeLabel = if (connectedCount == 1) "node" else "nodes"
		NotificationCompat.Builder(this, "NodusMeshChannelID")
			.setSmallIcon(android.R.drawable.ic_notification_overlay)
			.setContentTitle("Nodus is running")
			.setContentText("Connected to $connectedCount $nodeLabel")
			.setContentIntent(openAppIntent)
			.setPriority(NotificationCompat.PRIORITY_LOW)
			.setOnlyAlertOnce(true)
			.setAutoCancel(false)
			.addAction(
				0,
				"Quit App",
				pendingIntent
			).build()
	}

	private fun updateForegroundNodeCount(connectedCount: Int)
	{
		try
		{
			val manager = getSystemService(NotificationManager::class.java)
			manager.notify(100, buildForegroundNotification(connectedCount))
		}
		catch (e: SecurityException)
		{
			Log.w("MeshService", "Missing notification permission: ${e.message}")
			DiagnosticLogger.logError("MESH_NOTIFICATION", "SecurityException updating foreground notification", e)
		}
	}

	fun startMesh()
	{
		if (isQuitting) return
		if (isAdvertising.get() && isDiscovering.get()) return
		if (enforceRuntimePermissions && !hasRequiredMeshPermissions(this))
		{
			Log.w("MeshService", "Missing required Nearby permissions in startMesh")
			return
		}
		Log.d("MeshService", "Starting mesh advertising and discovery...")

		val advertisingOptions = AdvertisingOptions.Builder()
			.setStrategy(Strategy.P2P_CLUSTER)
			.build()

		val discoveryOptions = DiscoveryOptions.Builder()
			.setStrategy(Strategy.P2P_CLUSTER)
			.build()

		try
		{
			if (isAdvertising.compareAndSet(false, true))
			{
				meshTransport.startAdvertising(
					myUUID,
					this.serviceID,
					connectionLifecycleCallback,
					advertisingOptions
				)
					.addOnSuccessListener { Log.d("MeshService", "Advertising started successfully") }
					.addOnFailureListener { e ->
						val statusCode = (e as? ApiException)?.statusCode
						if (statusCode != ConnectionsStatusCodes.STATUS_ALREADY_ADVERTISING)
						{
							isAdvertising.set(false)
						}
						DiagnosticLogger.logError(
							"MESH_ADVERTISING",
							"startAdvertising failed (statusCode=${statusCode ?: "unknown"})",
							e
						)
						Log.e("MeshService", "Advertising failed: ${e.message}")
					}
			}

			if (isDiscovering.compareAndSet(false, true))
			{
				meshTransport.startDiscovery(
					this.serviceID,
					endpointDiscoveryCallback,
					discoveryOptions
				)
					.addOnSuccessListener { Log.d("MeshService", "Discovery started successfully") }
					.addOnFailureListener { e ->
						val statusCode = (e as? ApiException)?.statusCode
						if (statusCode != ConnectionsStatusCodes.STATUS_ALREADY_DISCOVERING)
						{
							isDiscovering.set(false)
						}
						DiagnosticLogger.logError(
							"MESH_DISCOVERY",
							"startDiscovery failed (statusCode=${statusCode ?: "unknown"})",
							e
						)
						Log.e("MeshService", "Discovery failed: ${e.message}")
					}
			}
		}
		catch (e: SecurityException)
		{
			Log.e("MeshService", "Missing Nearby permissions in startMesh: ${e.message}")
			DiagnosticLogger.logError("MESH_SERVICE", "SecurityException in startMesh", e)
			isAdvertising.set(false)
			isDiscovering.set(false)
			stopSelf()
			return
		}

		if (beaconJob?.isActive != true) startPresenceBeaconLoop()
	}

	private fun hasActiveVerificationLocked(): Boolean =
		PeerRepository.activeSasVerification.value != null ||
			localKeyPairs.isNotEmpty() ||
			pendingKexInitiations.isNotEmpty() ||
			pendingMutualVerifications.isNotEmpty()

	private fun clearLocalKexStateLocked(endpointId: String)
	{
		pendingKexInitiations.remove(endpointId)
		localKeyPairs.remove(endpointId)
		kexReplyTimeoutJobs.remove(endpointId)?.cancel()
	}

	private fun clearLocalKexPairLocked(endpointId: String, expectedPair: KeyPair): Boolean
	{
		val removed = localKeyPairs.remove(endpointId, expectedPair)
		if (removed)
		{
			kexReplyTimeoutJobs.remove(endpointId)?.cancel()
		}
		return removed
	}

	private fun scheduleKexReplyTimeoutLocked(endpointId: String, keyPair: KeyPair): Job
	{
		kexReplyTimeoutJobs.remove(endpointId)?.cancel()
		val timeoutMs = kexReplyTimeoutMs
		val timeoutJob = serviceScope.launch(start = CoroutineStart.LAZY) {
			val selfJob = coroutineContext[Job]
			delay(timeoutMs.milliseconds)
			val removed = synchronized(sasStateLock) {
				if (selfJob != null) kexReplyTimeoutJobs.remove(endpointId, selfJob)
				localKeyPairs.remove(endpointId, keyPair)
			}
			if (removed)
			{
				Log.w("MeshService", "KeyExchange reply timed out for $endpointId")
			}
		}
		kexReplyTimeoutJobs[endpointId] = timeoutJob
		return timeoutJob
	}

	private fun scheduleSasDialogTimeoutLocked(peerUuid: String, endpointId: String): Job
	{
		sasDialogTimeoutJob?.cancel()
		val timeoutMs = sasDialogTimeoutMs
		val timeoutJob = serviceScope.launch(start = CoroutineStart.LAZY) {
			val selfJob = coroutineContext[Job]
			delay(timeoutMs.milliseconds)
			val timedOut = synchronized(sasStateLock) {
				if (sasDialogTimeoutJob !== selfJob) return@synchronized false
				val current = PeerRepository.activeSasVerification.value
				current?.peerUuid == peerUuid && current.endpointId == endpointId
			}
			if (timedOut)
			{
				Log.w("MeshService", "SAS verification dialog timed out for $peerUuid ($endpointId)")
				rejectSasVerification(peerUuid, endpointId)
			}
		}
		sasDialogTimeoutJob = timeoutJob
		return timeoutJob
	}

	fun startKeyExchange(endpointId: String)
	{
		val peerUuid = connectedEndpoints[endpointId] ?: return
		synchronized(sasStateLock) {
			if (hasActiveVerificationLocked()) return
			confirmedSasPeers.remove(peerUuid)
			pendingPeerIdentities.remove(peerUuid)
			pendingPeerIdentityKeys.remove(peerUuid)
			sentIdentities.remove(endpointId)
			pendingKexInitiations.add(endpointId)
		}

		serviceScope.launch {
			var committed = false
			try
			{
				val keyPair = CryptoManager.generateEcKeyPair()
				val packet = buildKeyExchangePacket(
					isReply = false,
					peerUuid = peerUuid,
					ephPubBytes = keyPair.public.encoded
				) ?: return@launch

				val replyTimeoutJob = synchronized(sasStateLock) {
					if (!pendingKexInitiations.remove(endpointId)) return@synchronized null
					if (connectedEndpoints[endpointId] != peerUuid || hasActiveVerificationLocked())
					{
						return@synchronized null
					}
					localKeyPairs[endpointId] = keyPair
					committed = true
					scheduleKexReplyTimeoutLocked(endpointId, keyPair)
				} ?: return@launch

				meshTransport.sendPayload(endpointId, Payload.fromBytes(packet))
				replyTimeoutJob.start()
			}
			finally
			{
				if (!committed)
				{
					synchronized(sasStateLock) {
						pendingKexInitiations.remove(endpointId)
					}
				}
			}
		}
	}

	fun confirmSasVerification(peerUuid: String, endpointId: String) {
		val sessionKey = synchronized(sasStateLock) {
			val sk = activeSessionKeys[peerUuid]
			if (sk != null && activeSasEndpoints[peerUuid] == endpointId && connectedEndpoints[endpointId] == peerUuid) {
				confirmedSasPeers.add(peerUuid)
				lastKeyExchangeTime[endpointId] = System.currentTimeMillis()
				sasDialogTimeoutJob?.cancel()
				sasDialogTimeoutJob = null
				PeerRepository.clearSasVerification()
				sk
			} else {
				null
			}
		} ?: return

		serviceScope.launch {
			var shouldSend = false
			var shouldComplete = false
			synchronized(sasStateLock) {
				if (activeSessionKeys[peerUuid] === sessionKey && activeSasEndpoints[peerUuid] == endpointId) {
					shouldComplete = true
					if (!hasSentIdentityTo(endpointId)) {
						markIdentitySent(endpointId)
						shouldSend = true
					}
				}
			}
			if (shouldSend) {
				val idPacket = buildIdentityPacket(sessionKey) ?: run {
					synchronized(sasStateLock) {
						if (activeSessionKeys[peerUuid] === sessionKey && activeSasEndpoints[peerUuid] == endpointId) {
							sentIdentities.remove(endpointId)
							confirmedSasPeers.remove(peerUuid)
						}
					}
					return@launch
				}
				meshTransport.sendPayload(
					endpointId,
					Payload.fromBytes(idPacket)
				)
			}
			if (shouldComplete) {
				completeSasVerification(peerUuid, endpointId)
			}
		}
	}

	private fun completeSasVerification(peerUuid: String, endpointId: String)
	{
		var peerName = ""
		var publicKeyBase64 = ""
		var sessionKey: ByteArray? = null
		var myKeyPair: KeyPair? = null
		var peerEcdhPub: ByteArray? = null
		val ready = synchronized(sasStateLock) {
			if (activeSasEndpoints[peerUuid] != endpointId) return@synchronized false
			val pending = pendingPeerIdentities.remove(peerUuid) ?: return@synchronized false
			peerName = pending.first
			publicKeyBase64 = pending.second
			activeSasEndpoints.remove(peerUuid, endpointId)
			pendingPeerIdentityKeys.remove(peerUuid)
			sessionKey = activeSessionKeys.remove(peerUuid)
			myKeyPair = activeSasKeyPairs.remove(peerUuid)
			peerEcdhPub = peerEcdhPublicKeys.remove(peerUuid)
			clearLocalKexStateLocked(endpointId)
			sessionKey != null && myKeyPair != null && peerEcdhPub != null
		}
		if (!ready) return
		val resolvedSessionKey = sessionKey ?: return
		val resolvedKeyPair = myKeyPair ?: return
		val resolvedPeerEcdhPub = peerEcdhPub ?: return
		serviceScope.launch {
			val stored = ratchetLockFor(peerUuid).withLock {
				val state = CryptoManager.initRatchetSymmetric(
					sharedSecret = resolvedSessionKey,
					myInitialEcdhKeyPair = resolvedKeyPair,
					peerInitialEcdhPub = resolvedPeerEcdhPub,
					isLexicographicallySmaller = myUUID < peerUuid
				)
				secureKeyStore.storeRatchetState(peerUuid, state)
			}
			if (!stored)
			{
				synchronized(sasStateLock) {
					confirmedSasPeers.remove(peerUuid)
				}
				Log.e("MeshService", "Failed to store initial SAS ratchet state for $peerUuid")
				return@launch
			}
			nodeDao.insertNode(
				NodeEntity(
					peerUuid,
					peerName,
					publicKeyBase64,
					"VerifiedSAS",
					System.currentTimeMillis()
				)
			)
			synchronized(authStateLock) {
				if (connectedEndpoints[endpointId] == peerUuid)
				{
					authenticatedEndpoints.add(endpointId)
				}
				verifiedNodes.add(peerUuid)
			}
			PeerRepository.updatePeerDisplayName(peerUuid, peerName)
			PeerRepository.setPeerVerified(peerUuid, true)
		}
	}

	fun rejectSasVerification(peerUuid: String, endpointId: String)
	{
		synchronized(sasStateLock) {
			activeSasEndpoints.remove(peerUuid, endpointId)
			activeSessionKeys.remove(peerUuid)
			activeSasKeyPairs.remove(peerUuid)
			peerEcdhPublicKeys.remove(peerUuid)
			confirmedSasPeers.remove(peerUuid)
			pendingPeerIdentities.remove(peerUuid)
			pendingPeerIdentityKeys.remove(peerUuid)
			clearLocalKexStateLocked(endpointId)
			sentIdentities.remove(endpointId)
			sasDialogTimeoutJob?.cancel()
			sasDialogTimeoutJob = null
			PeerRepository.clearSasVerification()
		}
	}

	fun verifyPeer(targetUuid: String)
	{
		val timeoutJob = synchronized(sasStateLock) {
			if (hasActiveVerificationLocked()) return
			val job = serviceScope.launch(start = CoroutineStart.LAZY) {
				val selfJob = coroutineContext[Job]
				try
				{
					delay(mutualVerifyFallbackMs.milliseconds)
					val endpointId = connectedEndpoints.entries.firstOrNull { it.value == targetUuid }?.key
					if (endpointId == null)
					{
						synchronized(sasStateLock) {
							pendingMutualVerifications.remove(targetUuid, selfJob)
						}
						Log.w("MeshService", "Mutual verification failed for 2+ hop peer $targetUuid")
						return@launch
					}
					val existingNode = nodeDao.getNodeById(targetUuid)
					val canFallback = synchronized(sasStateLock) {
						if (!isActive) return@synchronized false
						pendingMutualVerifications.remove(targetUuid, selfJob)
					}
					if (canFallback &&
						existingNode?.trustStatus != "VerifiedMutual" &&
						existingNode?.trustStatus != "VerifiedSAS" &&
						PeerRepository.activeSasVerification.value == null
					)
					{
						Log.d("MeshService", "Mutual verification timed out for $targetUuid, falling back to SAS")
						startKeyExchange(endpointId)
					}
				}
				finally
				{
					synchronized(sasStateLock) {
						pendingMutualVerifications.remove(targetUuid, selfJob)
					}
				}
			}
			pendingMutualVerifications[targetUuid] = job
			job
		}
		requestMutualVerification(targetUuid)
		timeoutJob.start()
		val discoveredEpId = synchronized(authStateLock) {
			if (targetUuid in connectedEndpoints.values) null
			else discoveredEndpoints.entries.firstOrNull { it.value == targetUuid }?.key
		}
		if (discoveredEpId != null)
		{
			tryRequestConnection(discoveredEpId, targetUuid)
		}
	}

	fun requestMutualVerification(targetUuid: String)
	{
		serviceScope.launch {
			val timestamp = System.currentTimeMillis()
			val sig = secureKeyStore.signData("NODUS_MVR_V1:$myUUID:$targetUuid:$timestamp".toByteArray(Charsets.UTF_8))
			if (sig.isEmpty()) return@launch
			val reqBytes = myUUID.toByteArray(Charsets.UTF_8)
			val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)

			val buf = ByteBuffer.allocate(1 + 8 + 2 + reqBytes.size + 2 + targetBytes.size + 2 + sig.size)
			buf.put(PayloadType.MutualVerifyRequest.code)
			buf.putLong(timestamp)
			buf.putShort(reqBytes.size.toShort())
			buf.put(reqBytes)
			buf.putShort(targetBytes.size.toShort())
			buf.put(targetBytes)
			buf.putShort(sig.size.toShort())
			buf.put(sig)

			broadcastFlood(buf.array(), bypassRateLimit = true)
		}
	}

	fun sendEncryptedMessage(targetUuid: String, plaintext: String, onResult: (String?) -> Unit = {})
	{
		val trimmed = plaintext.trim()
		if (trimmed.isEmpty() || trimmed.length > CryptoManager.CHAR_LIMIT)
		{
			onResult(null)
			return
		}

		serviceScope.launch {
			var sentMsgId: String? = null
			try
			{
				sentMsgId = ratchetLockFor(targetUuid).withLock {
					val state = secureKeyStore.getRatchetState(targetUuid)
					if (state == null)
					{
						val node = nodeDao.getNodeById(targetUuid)
						if (node?.trustStatus == "VerifiedMutual" || node?.trustStatus == "VerifiedSAS")
						{
							initiateMultiHopKeyExchange(targetUuid)
						}
						return@withLock null
					}

					if (connectedEndpoints.none { (epId, uuid) -> epId in authenticatedEndpoints && uuid in verifiedNodes }) return@withLock null

					val now = System.currentTimeMillis()
					val prev = lastOutboundFloodTime.get()
					if (now - prev < RATE_LIMIT_MS || !lastOutboundFloodTime.compareAndSet(prev, now))
					{
						return@withLock null
					}

					val msgUuid = UUID.randomUUID()
					val msgId = msgUuid.toString()
					val aad = "$msgId:$myUUID:$targetUuid".toByteArray(Charsets.UTF_8)
					val (updatedState, ratchetCiphertext) = CryptoManager.ratchetEncrypt(state, trimmed, aad)
					val senderBytes = myUUID.toByteArray(Charsets.UTF_8)
					val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)

					val buf = ByteBuffer.allocate(1 + 16 + 2 + senderBytes.size + 2 + targetBytes.size + ratchetCiphertext.size)
					buf.put(PayloadType.ChatMessage.code)
					buf.putLong(msgUuid.mostSignificantBits)
					buf.putLong(msgUuid.leastSignificantBits)
					buf.putShort(senderBytes.size.toShort())
					buf.put(senderBytes)
					buf.putShort(targetBytes.size.toShort())
					buf.put(targetBytes)
					buf.put(ratchetCiphertext)

					if (!secureKeyStore.storeRatchetState(targetUuid, updatedState))
					{
						Log.e("MeshService", "Failed to persist ratchet state for $targetUuid; aborting send")
						return@withLock null
					}
					messageDao.insertMessage(
						MessageEntity(
							msgId,
							myUUID,
							targetUuid,
							trimmed,
							System.currentTimeMillis(),
							"SENT"
						)
					)
					broadcastFlood(buf.array(), bypassRateLimit = true)
					msgId
				}
			}
			finally
			{
				withContext(Dispatchers.Main + NonCancellable) {
					onResult(sentMsgId)
				}
			}
		}
	}

	private fun sendChatAck(targetUuid: String, msgUuid: UUID)
	{
		val senderBytes = myUUID.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		val sig = secureKeyStore.signData("$msgUuid:$myUUID:$targetUuid".toByteArray(Charsets.UTF_8))
		if (sig.isEmpty()) return

		val buf = ByteBuffer.allocate(1 + 16 + 2 + senderBytes.size + 2 + targetBytes.size + 2 + sig.size)
		buf.put(PayloadType.ChatAck.code)
		buf.putLong(msgUuid.mostSignificantBits)
		buf.putLong(msgUuid.leastSignificantBits)
		buf.putShort(senderBytes.size.toShort())
		buf.put(senderBytes)
		buf.putShort(targetBytes.size.toShort())
		buf.put(targetBytes)
		buf.putShort(sig.size.toShort())
		buf.put(sig)
		broadcastFlood(buf.array(), bypassRateLimit = true)
	}

	private class ParsedNameAndSignature(
		val rawName: String,
		val lengthPrefixedNameBytes: ByteArray,
		val signatureBytes: ByteArray
	)

	private fun upsertDirectPeerLocked(peerUuid: String, savedNode: NodeEntity?)
	{
		val isAuthenticatedDirect =
			connectedEndpoints.any { (ep, u) -> u == peerUuid && ep in authenticatedEndpoints }
		val existingPeer = PeerRepository.peers.value.firstOrNull { it.uuid == peerUuid }
		if (!isAuthenticatedDirect && existingPeer != null && existingPeer.isVerified && existingPeer.hops > 1) return
		val existingName = if (isAuthenticatedDirect)
		{
			existingPeer?.displayName ?: savedNode?.displayName
		}
		else
		{
			savedNode?.displayName ?: existingPeer?.displayName
		}
		PeerRepository.addOrUpdatePeer(
			Peer(
				displayName = existingName ?: "Node-${peerUuid.take(5)}",
				uuid = peerUuid,
				isVerified = isAuthenticatedDirect,
				hops = 1
			)
		)
	}

	private fun encodeBoundedDisplayName(name: String): ByteArray
	{
		val rawBytes = name.toByteArray(Charsets.UTF_8)
		val safeBytes = if (rawBytes.size <= MAX_DISPLAY_NAME_BYTES)
		{
			rawBytes
		}
		else
		{
			var end = MAX_DISPLAY_NAME_BYTES
			while (end > 0 && (rawBytes[end].toInt() and 0xC0) == 0x80) end--
			rawBytes.copyOf(end)
		}
		return ByteBuffer.allocate(2 + safeBytes.size).apply {
			putShort(safeBytes.size.toShort())
			put(safeBytes)
		}.array()
	}

	private fun parseDisplayNameAndSignature(buf: ByteBuffer): ParsedNameAndSignature?
	{
		if (buf.remaining() < 2) return null
		val nameLen = buf.short.toInt()
		if (nameLen < 0 || nameLen > MAX_DISPLAY_NAME_BYTES || buf.remaining() <= nameLen) return null
		val lengthPrefixedName = ByteArray(2 + nameLen)
		lengthPrefixedName[0] = (nameLen ushr 8).toByte()
		lengthPrefixedName[1] = nameLen.toByte()
		buf.get(lengthPrefixedName, 2, nameLen)
		val rawName = String(lengthPrefixedName, 2, nameLen, Charsets.UTF_8)
		val sigBytes = ByteArray(buf.remaining()).also { buf.get(it) }
		return ParsedNameAndSignature(
			rawName = rawName,
			lengthPrefixedNameBytes = lengthPrefixedName,
			signatureBytes = sigBytes
		)
	}

	private fun encodeMultiHopKexEphAndName(ephPubBytes: ByteArray, lengthPrefixedNameBytes: ByteArray): ByteArray =
		ByteBuffer.allocate(2 + ephPubBytes.size + lengthPrefixedNameBytes.size).apply {
			putShort(ephPubBytes.size.toShort())
			put(ephPubBytes)
			put(lengthPrefixedNameBytes)
		}.array()

	private suspend fun syncVerifiedPeerDisplayName(peerUuid: String, rawName: String)
	{
		val safeName = sanitizeDisplayName(rawName) ?: return
		nodeDao.updateDisplayName(peerUuid, safeName)
		PeerRepository.updatePeerDisplayName(peerUuid, safeName)
	}

	private fun sendMultiHopKeyExchangePacket(targetUuid: String, isReply: Boolean, ephPubBytes: ByteArray)
	{
		val timestamp = System.currentTimeMillis()
		val replyByte: Byte = if (isReply) 1 else 0
		val nameField = encodeBoundedDisplayName(currentSessionDisplayName)
		val ephAndName = encodeMultiHopKexEphAndName(ephPubBytes, nameField)
		val header = "NODUS_MHKEX_V1:$myUUID:$targetUuid:$timestamp:".toByteArray(Charsets.UTF_8) +
			byteArrayOf(replyByte)
		val signature = secureKeyStore.signData(header + ephAndName)
		if (signature.isEmpty()) return

		val senderBytes = myUUID.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		val buf = ByteBuffer.allocate(
			1 + 1 + 8 + 2 + senderBytes.size + 2 + targetBytes.size + ephAndName.size + signature.size
		)
		buf.put(PayloadType.MultiHopKeyExchange.code)
		buf.put(replyByte)
		buf.putLong(timestamp)
		buf.putShort(senderBytes.size.toShort())
		buf.put(senderBytes)
		buf.putShort(targetBytes.size.toShort())
		buf.put(targetBytes)
		buf.put(ephAndName)
		buf.put(signature)

		broadcastFlood(buf.array(), bypassRateLimit = true)
		Log.d("MeshService", "Sent MultiHopKeyExchange (isReply=$isReply) to $targetUuid")
	}

	private fun initiateMultiHopKeyExchange(targetUuid: String, isReply: Boolean = false, forceReset: Boolean = false)
	{
		if (!forceReset && secureKeyStore.getRatchetState(targetUuid) != null) return
		val keyPair = if (forceReset && !isReply)
		{
			CryptoManager.generateEcKeyPair().also { multiHopLocalKeyPairs[targetUuid] = it }
		}
		else
		{
			multiHopLocalKeyPairs.computeIfAbsent(targetUuid) { CryptoManager.generateEcKeyPair() }
		}
		sendMultiHopKeyExchangePacket(targetUuid, isReply, keyPair.public.encoded)
	}

	private fun broadcastPresenceBeaconNow()
	{
		if (isQuitting || !::meshTransport.isInitialized || !::secureKeyStore.isInitialized) return
		val hasVerifiedNeighbor = connectedEndpoints.any { (epId, uuid) ->
			epId in authenticatedEndpoints && uuid in verifiedNodes
		}
		if (!hasVerifiedNeighbor) return

		val timestamp = lastSentBeaconTimestamp.updateAndGet { prev ->
			maxOf(System.currentTimeMillis(), prev + 1)
		}
		val name = currentSessionDisplayName
		val uuidBytes = myUUID.toByteArray(Charsets.UTF_8)
		val nameBytes = name.toByteArray(Charsets.UTF_8)
		val sig = secureKeyStore.signData("$myUUID:$name:$timestamp".toByteArray(Charsets.UTF_8))
		if (sig.isEmpty()) return

		val beacon = ByteBuffer.allocate(1 + 8 + 2 + uuidBytes.size + 2 + nameBytes.size + 2 + sig.size).apply {
			put(PayloadType.PresenceBeacon.code)
			putLong(timestamp)
			putShort(uuidBytes.size.toShort())
			put(uuidBytes)
			putShort(nameBytes.size.toShort())
			put(nameBytes)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
		broadcastFlood(beacon, bypassRateLimit = true)
	}

	private fun startPresenceBeaconLoop()
	{
		beaconJob?.cancel()
		beaconJob = serviceScope.launch {
			while (isActive)
			{
				delay(beaconIntervalMs.milliseconds)
				if (!isAdvertising.get() || !isDiscovering.get()) startMesh()
				val now = System.currentTimeMillis()
				val directUuids = connectedEndpoints.values.toSet()
				peerLastSeen.entries.removeIf { (uuid, lastSeen) ->
					val isDirectOrPending = uuid in directUuids ||
						discoveredEndpoints.containsValue(uuid) ||
						initiatingEndpoints.containsValue(uuid)
					val isStale = !isDirectOrPending && (now - lastSeen) > stalePeerTimeoutMs
					if (isStale)
					{
						PeerRepository.removePeerByUUID(uuid)
					}
					isStale
				}
				discoveredEndpoints.entries.toList().forEach { (epId, uuid) ->
					val shouldRetry = synchronized(authStateLock) {
						!isQuitting &&
							uuid !in connectedEndpoints.values &&
							uuid !in initiatingEndpoints.values
					}
					if (shouldRetry)
					{
						tryRequestConnection(epId, uuid)
					}
				}
				broadcastPresenceBeaconNow()
			}
		}
	}

	private fun packFloodEnvelope(packetId: Long, ttl: Byte, innerPayload: ByteArray): ByteArray
	{
		val buffer = ByteBuffer.allocate(1 + 8 + 1 + innerPayload.size)
		buffer.put(PayloadType.FloodEnvelope.code)
		buffer.putLong(packetId)
		buffer.put(ttl)
		buffer.put(innerPayload)
		return buffer.array()
	}

	fun broadcastFlood(innerPayload: ByteArray, ttl: Byte = MAX_TTL, bypassRateLimit: Boolean = false): Boolean
	{
		val now = System.currentTimeMillis()
		if (!bypassRateLimit)
		{
			val prev = lastOutboundFloodTime.get()
			if (now - prev < RATE_LIMIT_MS) return false
			if (!lastOutboundFloodTime.compareAndSet(prev, now)) return false
		}

		val packetId = secureRandom.nextLong()
		synchronized(seenPacketIds) { seenPacketIds[packetId] = true }

		val envelope = packFloodEnvelope(packetId, ttl, innerPayload)
		var sentCount = 0
		connectedEndpoints.forEach { (epId, uuid) ->
			if (epId in authenticatedEndpoints && uuid in verifiedNodes)
			{
				Log.d("MeshService", "Sending flood packet ${innerPayload[0]} to verified peer $uuid")
				meshTransport.sendPayload(epId, Payload.fromBytes(envelope))
				sentCount++
			}
		}
		return sentCount > 0
	}

	@VisibleForTesting
	internal fun handleFloodEnvelope(fromEndpointId: String, body: ByteArray, bypassRateLimit: Boolean = false): Job?
	{
		val neighborUuid = connectedEndpoints[fromEndpointId] ?: return null
		val shouldDrop = synchronized(authStateLock) {
			if (fromEndpointId !in authenticatedEndpoints || neighborUuid !in verifiedNodes)
			{
				if (fromEndpointId in authInProgress)
				{
					if (body.size >= 10)
					{
						val packetId = ByteBuffer.wrap(body).long
						val queue = pendingFloodQueue.computeIfAbsent(fromEndpointId) { mutableListOf() }
						val alreadyQueued = queue.any { it.size >= 8 && ByteBuffer.wrap(it).long == packetId }
						if (!alreadyQueued && queue.size < 20) queue.add(body.copyOf())
					}
					return@synchronized true
				}
				Log.w("MeshService", "Dropped flood from unauthenticated neighbor $neighborUuid")
				return@synchronized true
			}
			false
		}
		if (shouldDrop) return null

		if (body.size < 10) return null
		val buffer = ByteBuffer.wrap(body)
		val packetId = buffer.long
		val ttl = buffer.get()
		if (ttl !in 1..MAX_TTL) return null

		val alreadySeen = synchronized(seenPacketIds) { seenPacketIds.containsKey(packetId) }
		if (alreadySeen) return null

		val innerPayload = ByteArray(buffer.remaining()).also { buffer.get(it) }
		val innerType = innerPayload.firstOrNull()?.let { PayloadType.fromByte(it) } ?: return null
		if (innerType != PayloadType.PresenceBeacon &&
			innerType != PayloadType.ChatMessage &&
			innerType != PayloadType.ChatAck &&
			innerType != PayloadType.MutualVerifyRequest &&
			innerType != PayloadType.MutualVerifyResponse &&
			innerType != PayloadType.MultiHopKeyExchange
		) return null

		if (!bypassRateLimit)
		{
			val now = System.currentTimeMillis()
			when (innerType)
			{
				PayloadType.PresenceBeacon -> {
					if (now - (lastInboundBeaconTime[fromEndpointId] ?: 0L) < RATE_LIMIT_MS) return null
					lastInboundBeaconTime[fromEndpointId] = now
				}
				PayloadType.ChatMessage -> {
					val window = inboundChatTimestamps.computeIfAbsent(fromEndpointId) { ArrayDeque() }
					synchronized(window) {
						while (window.isNotEmpty() && now - window.first() > CHAT_BURST_WINDOW_MS)
						{
							window.removeFirst()
						}
						if (window.size >= CHAT_BURST_LIMIT) return null
						window.addLast(now)
					}
				}
				else -> {
					val window = inboundControlTimestamps.computeIfAbsent(fromEndpointId) { ArrayDeque() }
					synchronized(window) {
						while (window.isNotEmpty() && now - window.first() > CONTROL_BURST_WINDOW_MS)
						{
							window.removeFirst()
						}
						if (window.size >= CONTROL_BURST_LIMIT) return null
						window.addLast(now)
					}
				}
			}
		}

		synchronized(seenPacketIds) {
			if (seenPacketIds.containsKey(packetId)) return null
			seenPacketIds[packetId] = true
		}
		val hops = (MAX_TTL - ttl) + 1

		val job = dispatchFloodedPayload(hops, innerPayload)

		if (ttl > 1) {
			val nextEnvelope = packFloodEnvelope(packetId, (ttl - 1).toByte(), innerPayload)
			connectedEndpoints.forEach { (epId, uuid) ->
				if (epId != fromEndpointId && epId in authenticatedEndpoints && uuid in verifiedNodes) {
					meshTransport.sendPayload(epId, Payload.fromBytes(nextEnvelope))
				}
			}
		}
		return job
	}

	private fun verifySignedPresenceBeacon(
		senderUuid: String,
		rawName: String,
		timestamp: Long,
		publicKeyBase64: String,
		sigBytes: ByteArray
	): Boolean
	{
		val pubKeyBytes = runCatching { Base64.decode(publicKeyBase64, Base64.NO_WRAP) }.getOrNull() ?: return false
		val signedData = "$senderUuid:$rawName:$timestamp".toByteArray(Charsets.UTF_8)
		if (!CryptoManager.verifySignature(pubKeyBytes, signedData, sigBytes))
		{
			Log.w("MeshService", "Invalid PresenceBeacon signature for $senderUuid")
			return false
		}
		return synchronized(timestampLock) {
			val prevTs = lastBeaconTimestamp[senderUuid] ?: 0L
			if (timestamp <= prevTs) false
			else {
				lastBeaconTimestamp[senderUuid] = timestamp
				true
			}
		}
	}

	private fun dispatchFloodedPayload(hops: Int, innerPayload: ByteArray): Job?
	{
		if (innerPayload.isEmpty()) return null
		val innerType = PayloadType.fromByte(innerPayload[0]) ?: return null
		val innerBody = innerPayload.copyOfRange(1, innerPayload.size)

		return when (innerType) {
			PayloadType.PresenceBeacon -> {
				val parsed = try
				{
					if (innerBody.size < 14) return null
					val buf = ByteBuffer.wrap(innerBody)
					val ts = buf.long
					val uuidLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < uuidLen + 2) return null
					val sender = ByteArray(uuidLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val nameLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < nameLen + 2) return null
					val name = ByteArray(nameLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val sigLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < sigLen) return null
					val sig = ByteArray(sigLen).also { buf.get(it) }
					if (buf.hasRemaining()) return null
					arrayOf(ts, sender, name, sig)
				}
				catch (_: BufferUnderflowException)
				{
					Log.w("MeshService", "Malformed PresenceBeacon dropped")
					return null
				}

				val timestamp = parsed[0] as Long
				val senderUuid = parsed[1] as String
				val rawName = parsed[2] as String
				val beaconName = sanitizeDisplayName(rawName)
				val sigBytes = parsed[3] as ByteArray
				if (senderUuid == myUUID || !isCanonicalUuid(senderUuid)) return null

				serviceScope.launch(floodDispatchDispatcher) {
					floodDispatchMutex.withLock {
						val savedNode = nodeDao.getNodeById(senderUuid)
						val hasAuthenticatedDirect = synchronized(authStateLock) {
							connectedEndpoints.any { (ep, u) -> u == senderUuid && ep in authenticatedEndpoints }
						}
						if (savedNode?.publicKey != null)
						{
							if (!verifySignedPresenceBeacon(senderUuid, rawName, timestamp, savedNode.publicKey, sigBytes))
							{
								return@withLock
							}
						}
						else if (hasAuthenticatedDirect)
						{
							return@withLock
						}
						else if (!peerLastSeen.containsKey(senderUuid) && peerLastSeen.size >= MAX_TRACKED_PEERS)
						{
							return@withLock
						}

						val isVerified = savedNode?.let {
							it.trustStatus == "VerifiedSAS" || it.trustStatus == "VerifiedMutual"
						} ?: false

						if (hasAuthenticatedDirect)
						{
							if (!isVerified) return@withLock
							nodeDao.updateLastSeen(senderUuid)
							if (beaconName != null)
							{
								nodeDao.updateDisplayName(senderUuid, beaconName)
								PeerRepository.updatePeerDisplayName(senderUuid, beaconName)
							}
							return@withLock
						}

						peerLastSeen[senderUuid] = System.currentTimeMillis()

						val existingPeerName = PeerRepository.peers.value.firstOrNull { it.uuid == senderUuid }?.displayName
						val resolvedName = if (savedNode != null)
						{
							beaconName ?: savedNode.displayName ?: "Node-${senderUuid.take(5)}"
						}
						else
						{
							existingPeerName ?: beaconName ?: "Node-${senderUuid.take(5)}"
						}

						PeerRepository.addOrUpdatePeer(
							Peer(
								displayName = resolvedName,
								uuid = senderUuid,
								isVerified = isVerified,
								hops = hops
							)
						)
						if (savedNode != null)
						{
							nodeDao.updateLastSeen(senderUuid)
							if (beaconName != null)
							{
								nodeDao.updateDisplayName(senderUuid, beaconName)
							}
						}
					}
				}
			}

			PayloadType.MutualVerifyRequest -> {
				val parsed = try
				{
					if (innerBody.size < 14) return null
					val buf = ByteBuffer.wrap(innerBody)
					val ts = buf.long
					val reqLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < reqLen + 4) return null
					val req = ByteArray(reqLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val targetLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < targetLen + 2) return null
					val target = ByteArray(targetLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val sigLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < sigLen) return null
					val sig = ByteArray(sigLen).also { buf.get(it) }
					if (buf.hasRemaining()) return null
					arrayOf(ts, req, target, sig)
				}
				catch (_: BufferUnderflowException)
				{
					Log.w("MeshService", "Malformed MutualVerifyRequest dropped")
					return null
				}
				val reqTimestamp = parsed[0] as Long
				val requesterUuid = parsed[1] as String
				val targetUuid = parsed[2] as String
				val reqSig = parsed[3] as ByteArray
				if (requesterUuid == myUUID || targetUuid == myUUID) return null
				if (!isCanonicalUuid(requesterUuid) || !isCanonicalUuid(targetUuid)) return null

				serviceScope.launch(floodDispatchDispatcher) {
					floodDispatchMutex.withLock {
						val requesterNode = nodeDao.getNodeById(requesterUuid)
						val isRequesterTrusted = requesterNode?.trustStatus == "VerifiedSAS" || requesterNode?.trustStatus == "VerifiedMutual"
						val reqPubB64 = requesterNode?.publicKey
						if (!isRequesterTrusted || reqPubB64 == null) return@withLock

						val reqPubBytes = runCatching { Base64.decode(reqPubB64, Base64.NO_WRAP) }.getOrNull() ?: return@withLock
						val reqSignedData = "NODUS_MVR_V1:$requesterUuid:$targetUuid:$reqTimestamp".toByteArray(Charsets.UTF_8)
						if (!CryptoManager.verifySignature(reqPubBytes, reqSignedData, reqSig))
						{
							Log.w("MeshService", "Invalid MutualVerifyRequest signature from $requesterUuid")
							return@withLock
						}
						val isNewerReq = synchronized(timestampLock) {
							val prevReqTs = lastMutualReqTimestamp[requesterUuid] ?: 0L
							if (reqTimestamp <= prevReqTs) false
							else {
								lastMutualReqTimestamp[requesterUuid] = reqTimestamp
								true
							}
						}
						if (!isNewerReq) return@withLock

						val targetNode = nodeDao.getNodeById(targetUuid)
						val isTrusted = targetNode?.trustStatus == "VerifiedSAS" ||
								targetNode?.trustStatus == "VerifiedMutual"

						Log.d("MeshService", "Bridge lookup for $targetUuid: trusted=$isTrusted, hasKey=${targetNode?.publicKey != null}")
						if (isTrusted && targetNode.publicKey != null) {
							val respTs = System.currentTimeMillis()
							val attestationPayload = "NODUS_MV_V1:$requesterUuid:$myUUID:$targetUuid:${targetNode.publicKey}:$respTs".toByteArray(Charsets.UTF_8)
							val signature = secureKeyStore.signData(attestationPayload)
							if (signature.isEmpty()) return@withLock

							val reqBytes = requesterUuid.toByteArray(Charsets.UTF_8)
							val bridgeBytes = myUUID.toByteArray(Charsets.UTF_8)
							val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
							val pubKeyBytes = targetNode.publicKey.toByteArray(Charsets.UTF_8)

							val out = ByteBuffer.allocate(
								1 + 8 + 2 + reqBytes.size + 2 + bridgeBytes.size + 2 + targetBytes.size + 2 + pubKeyBytes.size + signature.size
							)
							out.put(PayloadType.MutualVerifyResponse.code)
							out.putLong(respTs)
							out.putShort(reqBytes.size.toShort())
							out.put(reqBytes)
							out.putShort(bridgeBytes.size.toShort())
							out.put(bridgeBytes)
							out.putShort(targetBytes.size.toShort())
							out.put(targetBytes)
							out.putShort(pubKeyBytes.size.toShort())
							out.put(pubKeyBytes)
							out.put(signature)

							val packetBytes = out.array()
							serviceScope.launch {
								delay(600L.milliseconds)
								broadcastFlood(packetBytes, bypassRateLimit = true)
							}
						}
						else
						{
							Log.w("MeshService", "Bridge cannot vouch for $targetUuid (trusted=$isTrusted, hasKey=${targetNode?.publicKey != null})")
							return@withLock
						}
					}
				}
			}

			PayloadType.MutualVerifyResponse -> {
				try
				{
					if (innerBody.size < 16) return null
					val buf = ByteBuffer.wrap(innerBody)
					val respTs = buf.long

					val reqLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < reqLen + 6) return null
					val requesterUuid =
						ByteArray(reqLen).also { buf.get(it) }.toString(Charsets.UTF_8)

					val bridgeLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < bridgeLen + 4) return null
					val bridgeUuid =
						ByteArray(bridgeLen).also { buf.get(it) }.toString(Charsets.UTF_8)

					val targetLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < targetLen + 2) return null
					val targetUuid =
						ByteArray(targetLen).also { buf.get(it) }.toString(Charsets.UTF_8)

					if (targetUuid != myUUID && requesterUuid != myUUID) return null
					if (!isCanonicalUuid(requesterUuid) || !isCanonicalUuid(bridgeUuid) || !isCanonicalUuid(targetUuid)) return null

					val pubKeyLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < pubKeyLen) return null
					val targetPubKeyBase64 =
						ByteArray(pubKeyLen).also { buf.get(it) }.toString(Charsets.UTF_8)

					val signatureBytes = ByteArray(buf.remaining()).also { buf.get(it) }
					val isValidEcKey = runCatching {
						val raw = Base64.decode(targetPubKeyBase64, Base64.NO_WRAP)
						Base64.encodeToString(raw, Base64.NO_WRAP) == targetPubKeyBase64 &&
							KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(raw)) != null
					}.getOrDefault(false)
					if (!isValidEcKey) return null
					if (requesterUuid == myUUID && !pendingMutualVerifications.containsKey(targetUuid)) return null

					serviceScope.launch(floodDispatchDispatcher) {
						floodDispatchMutex.withLock {
							val bridgeNode = nodeDao.getNodeById(bridgeUuid)
							val isBridgeTrusted =
								bridgeNode?.trustStatus == "VerifiedSAS" || bridgeNode?.trustStatus == "VerifiedMutual"

							Log.d(
								"MeshService",
								"VerifyResponse from bridge $bridgeUuid: bridgeTrusted=$isBridgeTrusted"
							)
							if (isBridgeTrusted && bridgeNode.publicKey != null)
							{
								val bridgePubKeyBytes =
									Base64.decode(bridgeNode.publicKey, Base64.NO_WRAP)
								val attestationPayload =
									"NODUS_MV_V1:$requesterUuid:$bridgeUuid:$targetUuid:$targetPubKeyBase64:$respTs".toByteArray(Charsets.UTF_8)

								val isValid = CryptoManager.verifySignature(
									publicKeyBytes = bridgePubKeyBytes,
									data = attestationPayload,
									signatureBytes = signatureBytes
								)
								if (!isValid)
								{
									Log.w("MeshService", "Invalid MutualVerifyResponse signature for $targetUuid from $bridgeUuid")
									return@withLock
								}
								val respKey = "$bridgeUuid:$targetUuid:$requesterUuid"
								val isNewerResp = synchronized(timestampLock) {
									val prevRespTs = lastMutualRespTimestamp[respKey] ?: 0L
									if (respTs <= prevRespTs) false
									else {
										lastMutualRespTimestamp[respKey] = respTs
										true
									}
								}
								if (!isNewerResp) return@withLock

								if (targetUuid == myUUID)
								{
									val existing = nodeDao.getNodeById(requesterUuid)
									val alreadyVerified = existing?.trustStatus == "VerifiedSAS" || existing?.trustStatus == "VerifiedMutual"
									if (!alreadyVerified && !pendingMutualVerifications.containsKey(requesterUuid))
									{
										serviceScope.launch {
											delay(600L.milliseconds)
											verifyPeer(requesterUuid)
										}
									}
									return@withLock
								}

								val cancelledJob = synchronized(sasStateLock) {
									pendingMutualVerifications.remove(targetUuid)
								}
								if (cancelledJob == null) return@withLock
								cancelledJob.cancel()
								val existingTarget = nodeDao.getNodeById(targetUuid)
								if (existingTarget?.trustStatus == "VerifiedSAS" || existingTarget?.trustStatus == "VerifiedMutual")
								{
									Log.w("MeshService", "Ignoring MutualVerifyResponse for already verified $targetUuid")
									return@withLock
								}
								val insertedId = nodeDao.insertNodeIfAbsent(
									NodeEntity(
										nodeId = targetUuid,
										displayName = getPeerLabel(targetUuid),
										publicKey = targetPubKeyBase64,
										trustStatus = "VerifiedMutual",
										lastSeen = System.currentTimeMillis()
									)
								)
								if (insertedId == -1L) return@withLock
								verifiedNodes.add(targetUuid)
								connectedEndpoints.entries.firstOrNull { (ep, u) ->
									u == targetUuid && ep !in authenticatedEndpoints && ep !in authInProgress }?.key?.let { openEp ->
										serviceScope.launch {
											delay(2500L.milliseconds)
											val shouldChallenge = synchronized(authStateLock) {
												connectedEndpoints[openEp] == targetUuid &&
													openEp !in authenticatedEndpoints &&
													openEp !in authInProgress
											}
											if (shouldChallenge)
											{
												sendAuthChallenge(openEp)
											}
										}
									}
								val hops = if (connectedEndpoints.containsValue(targetUuid)) 1 else 2
								PeerRepository.addOrUpdatePeer(
									Peer(
										getPeerLabel(targetUuid),
										targetUuid,
										true,
										hops
									)
								)
								PeerRepository.setPeerVerified(targetUuid, true)
								showMutualVerificationNotification(targetUuid, bridgeUuid)
								Log.d("MeshService", "Mutually verified $targetUuid via bridge $bridgeUuid")
								ratchetLockFor(targetUuid).withLock {
									initiateMultiHopKeyExchange(targetUuid)
								}
							}
						}
					}
				}
				catch (_: BufferUnderflowException)
				{
					Log.w("MeshService", "Malformed MutualVerifyResponse packet dropped")
					null
				}
			}

			PayloadType.MultiHopKeyExchange -> {
				if (innerBody.size < 17) return null

				val buf = ByteBuffer.wrap(innerBody)
				val replyByte = buf.get()
				if (replyByte != 0.toByte() && replyByte != 1.toByte()) return null
				val isReply = replyByte == 1.toByte()
				val timestamp = buf.long
				val senderLen = buf.short.toInt()
				if (senderLen < 0 || buf.remaining() < senderLen + 2) return null

				val senderUuid = ByteArray(senderLen).also { buf.get(it) }.toString(Charsets.UTF_8)
				val targetLen = buf.short.toInt()
				if (targetLen < 0 || buf.remaining() < targetLen + 2) return null

				val targetUuid = ByteArray(targetLen).also { buf.get(it) }.toString(Charsets.UTF_8)
				if (targetUuid != myUUID || senderUuid == myUUID || !isCanonicalUuid(senderUuid)) return null

				val ephLen = buf.short.toInt()
				if (ephLen < 0 || buf.remaining() < ephLen + 2) return null

				val peerEphPub = ByteArray(ephLen).also { buf.get(it) }
				val nameAndSig = parseDisplayNameAndSignature(buf) ?: run {
					Log.w("MeshService", "Malformed MultiHopKeyExchange dropped")
					return null
				}
				val rawName = nameAndSig.rawName
				val signatureBytes = nameAndSig.signatureBytes
				val ephAndName = encodeMultiHopKexEphAndName(peerEphPub, nameAndSig.lengthPrefixedNameBytes)

				serviceScope.launch(floodDispatchDispatcher) {
					floodDispatchMutex.withLock {
						val senderNode = nodeDao.getNodeById(senderUuid)
						val isTrusted = senderNode?.trustStatus == "VerifiedMutual" ||
						senderNode?.trustStatus == "VerifiedSAS"
						if (!isTrusted || senderNode.publicKey == null) return@withLock
						val senderPubKeyBytes = Base64.decode(senderNode.publicKey, Base64.NO_WRAP)
						val signedData = "NODUS_MHKEX_V1:$senderUuid:$myUUID:$timestamp:".toByteArray(Charsets.UTF_8) +
							byteArrayOf(replyByte) + ephAndName
						val isValid = CryptoManager.verifySignature(
							publicKeyBytes = senderPubKeyBytes,
							data = signedData,
							signatureBytes = signatureBytes
						)
						if (!isValid)
						{
							Log.w("MeshService", "Invalid MultiHopKeyExchange signature from $senderUuid")
							return@withLock
						}

						ratchetLockFor(senderUuid).withLock {
							val prevTs = lastMultiHopTimestamp[senderUuid] ?: 0L
							if (timestamp <= prevTs)
							{
								Log.w("MeshService", "Replayed or stale MultiHopKeyExchange from $senderUuid")
								return@withLock
							}

							val existingState = secureKeyStore.getRatchetState(senderUuid)
							if (existingState != null)
							{
								val matchesInitialExchange = !isReply &&
									existingState.recvCount == 0 &&
									existingState.prevChainLen == 0 &&
									existingState.dhrPublic.contentEquals(peerEphPub)
								if (matchesInitialExchange && (existingState.sendCount == 0 || myUUID > senderUuid))
								{
									lastMultiHopTimestamp[senderUuid] = timestamp
									syncVerifiedPeerDisplayName(senderUuid, rawName)
									sendMultiHopKeyExchangePacket(senderUuid, isReply = true, ephPubBytes = existingState.dhsPublic)
									return@withLock
								}
								val needsFreshReinit = matchesInitialExchange && myUUID < senderUuid && existingState.sendCount > 0
								if (!needsFreshReinit)
								{
									if (isReply || (myUUID < senderUuid && existingState.initializedFromReply))
									{
										Log.d("MeshService", "Ignoring MultiHopKeyExchange for $senderUuid; ratchet already active")
										return@withLock
									}
									val hasTraffic = existingState.sendCount > 0 || existingState.recvCount > 0 || existingState.prevChainLen > 0
									if (hasTraffic)
									{
										Log.d("MeshService", "Ignoring MultiHopKeyExchange for $senderUuid; ratchet has traffic")
										return@withLock
									}
								}
							}

							if (existingState == null && !isReply && multiHopLocalKeyPairs.containsKey(senderUuid) && myUUID < senderUuid)
							{
								syncVerifiedPeerDisplayName(senderUuid, rawName)
								multiHopLocalKeyPairs[senderUuid]?.let { existingPair ->
									sendMultiHopKeyExchangePacket(senderUuid, isReply = false, ephPubBytes = existingPair.public.encoded)
								}
								return@withLock
							}

							val myKeyPair = if (isReply)
							{
								multiHopLocalKeyPairs[senderUuid] ?: return@withLock
							}
							else
							{
								CryptoManager.generateEcKeyPair()
							}

							val sharedSecret = try
							{
								CryptoManager.deriveSharedSecret(myKeyPair.private, peerEphPub)
							}
							catch (e: Exception)
							{
								Log.w("MeshService", "Invalid MultiHopKeyExchange key from $senderUuid: ${e.message}")
								return@withLock
							}
							val state = CryptoManager.initRatchetSymmetric(
								sharedSecret = sharedSecret,
								myInitialEcdhKeyPair = myKeyPair,
								peerInitialEcdhPub = peerEphPub,
								isLexicographicallySmaller = myUUID < senderUuid,
								initializedFromReply = isReply
							)
							if (secureKeyStore.storeRatchetState(senderUuid, state))
							{
								lastMultiHopTimestamp[senderUuid] = timestamp
								multiHopLocalKeyPairs.remove(senderUuid)
								syncVerifiedPeerDisplayName(senderUuid, rawName)
								if (!isReply)
								{
									sendMultiHopKeyExchangePacket(senderUuid, isReply = true, ephPubBytes = myKeyPair.public.encoded)
								}
							}
							Log.d("MeshService", "Initialized multi-hop ratchet state with $senderUuid")
						}
					}
				}
			}

			PayloadType.ChatMessage -> {
				val (msgUuid, senderUuid, ratchetPacket) = try
				{
					if (innerBody.size < 20) return null
					val buf = ByteBuffer.wrap(innerBody)
					val id = UUID(buf.long, buf.long)
					val senderLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < senderLen + 2) return null
					val sender = ByteArray(senderLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val targetLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < targetLen) return null
					val target = ByteArray(targetLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					if (target != myUUID) return null
					Triple(id, sender, ByteArray(buf.remaining()).also { buf.get(it) })
				}
				catch (_: BufferUnderflowException)
				{
					Log.w("MeshService", "Malformed ChatMessage dropped")
					return null
				}

				val msgIdStr = msgUuid.toString()
				if (senderUuid == myUUID || !isCanonicalUuid(senderUuid)) return null
				serviceScope.launch(floodDispatchDispatcher) {
					floodDispatchMutex.withLock {
						val isVerifiedSender = senderUuid in verifiedNodes || nodeDao.getNodeById(senderUuid)?.let {
							it.trustStatus == "VerifiedSAS" || it.trustStatus == "VerifiedMutual"
						} == true
						if (!isVerifiedSender) return@withLock
						verifiedNodes.add(senderUuid)
						ratchetLockFor(senderUuid).withLock {
							val alreadySeen = synchronized(seenMessageIds) { seenMessageIds.containsKey(msgIdStr) }
							if (alreadySeen) return@withLock

							val currentState = secureKeyStore.getRatchetState(senderUuid) ?: return@withLock
							try
							{
								val aad = "$msgIdStr:$senderUuid:$myUUID".toByteArray(Charsets.UTF_8)
								val (updatedState, decryptedText) = CryptoManager.ratchetDecrypt(currentState, ratchetPacket, aad)
								if (decryptedText.length > CryptoManager.CHAR_LIMIT)
								{
									Log.w("MeshService", "Rejected oversized ChatMessage (${decryptedText.length} chars) from $senderUuid")
									return@withLock
								}
								if (!secureKeyStore.storeRatchetState(senderUuid, updatedState))
								{
									Log.e("MeshService", "Failed to persist ratchet state for $senderUuid; dropping message")
									return@withLock
								}
								synchronized(seenMessageIds) { seenMessageIds[msgIdStr] = true }
								messageDao.insertMessage(
									MessageEntity(
										msgIdStr,
										senderUuid,
										myUUID,
										decryptedText,
										System.currentTimeMillis(),
										"DELIVERED"
									)
								)
								if (PeerRepository.activeChatPeerUuid != senderUuid)
								{
									val senderName = PeerRepository.peers.value.firstOrNull { it.uuid == senderUuid }
										?.displayName?.takeUnless { it.startsWith("Node-") }
										?: nodeDao.getNodeById(senderUuid)?.displayName
										?: "Node-${senderUuid.take(5)}"
									showIncomingMessageNotification(senderUuid, senderName, decryptedText)
								}
								sendChatAck(senderUuid, msgUuid)
							}
							catch (e: Exception)
							{
								Log.e("MeshService", "Ratchet decryption failed from $senderUuid: ${e.message}")
							}
						}
					}
				}
			}

			PayloadType.ChatAck -> {
				val parsed = try
				{
					if (innerBody.size < 22) return null
					val buf = ByteBuffer.wrap(innerBody)
					val id = UUID(buf.long, buf.long)
					val senderLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < senderLen + 4) return null
					val sender = ByteArray(senderLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val targetLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < targetLen + 2) return null
					val target = ByteArray(targetLen).also { buf.get(it) }.toString(Charsets.UTF_8)
					val sigLen = buf.short.toInt() and 0xFFFF
					if (buf.remaining() < sigLen) return null
					val sig = ByteArray(sigLen).also { buf.get(it) }
					if (buf.hasRemaining()) return null
					arrayOf(id, sender, target, sig)
				}
				catch (_: BufferUnderflowException)
				{
					Log.w("MeshService", "Malformed ChatAck dropped")
					return null
				}
				val msgUuid = parsed[0] as UUID
				val senderUuid = parsed[1] as String
				val targetUuid = parsed[2] as String
				val sigBytes = parsed[3] as ByteArray
				if (targetUuid == myUUID && senderUuid != myUUID && isCanonicalUuid(senderUuid))
				{
					val job = serviceScope.launch(floodDispatchDispatcher) {
						floodDispatchMutex.withLock {
							val senderNode = nodeDao.getNodeById(senderUuid)
							val isTrusted = senderNode?.trustStatus == "VerifiedSAS" || senderNode?.trustStatus == "VerifiedMutual"
							val pubKeyB64 = senderNode?.publicKey
							if (!isTrusted || pubKeyB64 == null) return@withLock
							val pubKeyBytes = runCatching { Base64.decode(pubKeyB64, Base64.NO_WRAP) }.getOrNull() ?: return@withLock
							val signedData = "$msgUuid:$senderUuid:$myUUID".toByteArray(Charsets.UTF_8)
							if (!CryptoManager.verifySignature(pubKeyBytes, signedData, sigBytes))
							{
								Log.w("MeshService", "Invalid ChatAck signature from $senderUuid")
								return@withLock
							}
							messageDao.updateMessageStatus(msgUuid.toString(), senderUuid, "DELIVERED")
						}
					}
					Log.d("MeshService", "Received delivery ACK from $senderUuid for $msgUuid")
					job
				}
				else null
			}

			else -> null
		}
	}

	private fun getPeerLabel(uuid: String): String
	{
		return PeerRepository.peers.value.firstOrNull { it.uuid == uuid }?.displayName ?: "Node-${uuid.take(5)}"
	}

	private fun showMutualVerificationNotification(verifiedUuid: String, bridgeUuid: String)
	{
		val peerLabel = getPeerLabel(verifiedUuid)
		val bridgeLabel = getPeerLabel(bridgeUuid)
		val message = "$peerLabel has been verified by mutual nodes $bridgeLabel"
		PeerRepository.emitMutualVerification(message)

		val notif = NotificationCompat.Builder(this, "NodusMeshChannelID")
			.setSmallIcon(android.R.drawable.ic_dialog_info)
			.setContentTitle("Peer Mutually Verified")
			.setContentText("Verified $peerLabel via mutual node $bridgeLabel")
			.setPriority(NotificationCompat.PRIORITY_DEFAULT)
			.setAutoCancel(true)
			.build()

		try
		{
			val manager = getSystemService(NotificationManager::class.java)
			manager.notify(notificationIdFor("mv:$verifiedUuid"), notif)
		}
		catch (e: SecurityException)
		{
			Log.w("MeshService", "Missing notification permission: ${e.message}")
			DiagnosticLogger.logError("MESH_NOTIFICATION", "SecurityException posting mutual verification notification", e)
		}
	}

	private fun showIncomingMessageNotification(senderUuid: String, senderName: String, messageText: String)
	{
		val notifId = notificationIdFor("msg:$senderUuid")
		val openAppIntent = PendingIntent.getActivity(
			this,
			notifId,
			Intent(this, MainActivity::class.java).apply {
				flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
				putExtra("NAVIGATE_TO_PEER", senderUuid)
			},
			PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
		)

		val notif = NotificationCompat.Builder(this, "NodusMessagesChannelID")
			.setSmallIcon(android.R.drawable.ic_dialog_email)
			.setContentTitle(senderName)
			.setContentText(messageText)
			.setStyle(NotificationCompat.BigTextStyle().bigText(messageText))
			.setContentIntent(openAppIntent)
			.setPriority(NotificationCompat.PRIORITY_HIGH)
			.setAutoCancel(true)
			.build()

		try
		{
			val manager = getSystemService(NotificationManager::class.java)
			manager.notify(notifId, notif)
		}
		catch (e: SecurityException)
		{
			Log.w("MeshService", "Missing notification permission: ${e.message}")
			DiagnosticLogger.logError("MESH_NOTIFICATION", "SecurityException posting incoming message notification", e)
		}
	}

	private fun sendAuthChallenge(endpointId: String)
	{
		val nonce = ByteArray(32).also { secureRandom.nextBytes(it) }
		synchronized(authStateLock) {
			if (!connectedEndpoints.containsKey(endpointId)) return
			pendingAuthChallenges[endpointId] = nonce
			authInProgress.add(endpointId)
			authTimeoutJobs.remove(endpointId)?.cancel()
			authTimeoutJobs[endpointId] = serviceScope.launch {
				delay(authChallengeTimeoutMs.milliseconds)
				val timedOut = synchronized(authStateLock) {
					if (endpointId !in authenticatedEndpoints && connectedEndpoints.containsKey(endpointId))
					{
						pendingAuthChallenges.remove(endpointId)
						authInProgress.remove(endpointId)
						pendingFloodQueue.remove(endpointId)
						true
					}
					else false
				}
				if (timedOut)
				{
					Log.w("MeshService", "Auth challenge timed out for $endpointId, disconnecting")
					DiagnosticLogger.logError("MESH_AUTH", "Auth challenge timed out; disconnecting endpoint")
					meshTransport.disconnectFromEndpoint(endpointId)
				}
			}
		}
		val packet = byteArrayOf(PayloadType.VerifyChallenge.code) + nonce
		meshTransport.sendPayload(endpointId, Payload.fromBytes(packet))
	}
}
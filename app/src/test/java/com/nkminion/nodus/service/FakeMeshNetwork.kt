package com.nkminion.nodus.service

import com.google.android.gms.common.api.Status
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.nkminion.nodus.crypto.CryptoManager
import com.nkminion.nodus.crypto.KeyStoreProvider
import com.nkminion.nodus.crypto.RatchetState
import com.nkminion.nodus.dao.MessageDao
import com.nkminion.nodus.dao.NodeDao
import com.nkminion.nodus.data.PayloadType
import com.nkminion.nodus.entity.MessageEntity
import com.nkminion.nodus.entity.NodeEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import org.robolectric.Robolectric
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.Signature
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal class InMemoryNodeDao : NodeDao {
	private val lock = Any()
	private val nodes = LinkedHashMap<String, NodeEntity>()
	private val verifiedFlow = MutableStateFlow<List<NodeEntity>>(emptyList())

	private fun refreshVerifiedFlowLocked() {
		verifiedFlow.value = nodes.values.filter {
			it.trustStatus == "VerifiedMutual" || it.trustStatus == "VerifiedSAS"
		}
	}

	override suspend fun insertNode(node: NodeEntity) {
		synchronized(lock) {
			nodes[node.nodeId] = node
			refreshVerifiedFlowLocked()
		}
	}

	override suspend fun insertNodeIfAbsent(node: NodeEntity): Long {
		synchronized(lock) {
			if (nodes.containsKey(node.nodeId)) return -1L
			nodes[node.nodeId] = node
			refreshVerifiedFlowLocked()
			return 1L
		}
	}

	override suspend fun getNodeById(nodeId: String): NodeEntity? {
		synchronized(lock) {
			return nodes[nodeId]
		}
	}

	override fun getVerifiedNodes(): Flow<List<NodeEntity>> = verifiedFlow

	override suspend fun updateLastSeen(nodeId: String, timestamp: Long) {
		synchronized(lock) {
			nodes[nodeId]?.let { existing ->
				nodes[nodeId] = existing.copy(lastSeen = timestamp)
			}
		}
	}

	override suspend fun updateDisplayName(nodeId: String, displayName: String) {
		synchronized(lock) {
			nodes[nodeId]?.let { existing ->
				nodes[nodeId] = existing.copy(displayName = displayName)
			}
		}
	}
}

internal class InMemoryMessageDao : MessageDao {
	private val lock = Any()
	private val messages = LinkedHashMap<String, MessageEntity>()
	private val flow = MutableStateFlow<List<MessageEntity>>(emptyList())

	override suspend fun insertMessage(message: MessageEntity) {
		synchronized(lock) {
			if (!messages.containsKey(message.messageId)) {
				messages[message.messageId] = message
				flow.value = messages.values.toList()
			}
		}
	}

	override fun getMessagesForPeer(peerId: String): Flow<List<MessageEntity>> =
		flow.map { list ->
			list.filter { it.senderId == peerId || it.recipientId == peerId }
				.sortedBy { it.timestamp }
		}

	override suspend fun updateMessageStatus(messageId: String, senderUuid: String, status: String) {
		synchronized(lock) {
			val existing = messages[messageId]
			if (existing != null && existing.recipientId == senderUuid) {
				messages[messageId] = existing.copy(status = status)
				flow.value = messages.values.toList()
			}
		}
	}

	override fun getMessagedPeerIds(myUuid: String): Flow<List<String>> =
		flow.map { list ->
			list.filter { it.senderId == myUuid || it.recipientId == myUuid }
				.groupBy { if (it.senderId == myUuid) it.recipientId else it.senderId }
				.entries
				.sortedByDescending { (_, msgs) -> msgs.maxOf { it.timestamp } }
				.map { it.key }
		}

	fun allMessages(): List<MessageEntity> = synchronized(lock) { messages.values.toList() }
}

internal class InMemoryKeyStore : KeyStoreProvider {
	val identityKeyPair: KeyPair = CryptoManager.generateEcKeyPair()
	private val ratchetStates = ConcurrentHashMap<String, RatchetState>()

	val publicKeyBase64: String
		get() = Base64.getEncoder().encodeToString(identityKeyPair.public.encoded)

	override fun getMyIdentityPublicKeyBytes(): ByteArray = identityKeyPair.public.encoded.copyOf()

	override fun signData(data: ByteArray): ByteArray {
		val signature = Signature.getInstance("SHA256withECDSA")
		signature.initSign(identityKeyPair.private)
		signature.update(data)
		return signature.sign()
	}

	override fun storeRatchetState(peerUuid: String, state: RatchetState): Boolean {
		ratchetStates[peerUuid] = copyState(state)
		return true
	}

	override fun getRatchetState(peerUuid: String): RatchetState? =
		ratchetStates[peerUuid]?.let(::copyState)

	private fun copyState(s: RatchetState): RatchetState = RatchetState(
		dhsPrivate = s.dhsPrivate.copyOf(),
		dhsPublic = s.dhsPublic.copyOf(),
		dhrPublic = s.dhrPublic?.copyOf(),
		rootKey = s.rootKey.copyOf(),
		sendChainKey = s.sendChainKey?.copyOf(),
		recvChainKey = s.recvChainKey?.copyOf(),
		sendCount = s.sendCount,
		recvCount = s.recvCount,
		prevChainLen = s.prevChainLen,
		needsDhRatchet = s.needsDhRatchet,
		skippedKeys = s.skippedKeys.mapValuesTo(mutableMapOf()) { (_, v) -> v.copyOf() },
		initializedFromReply = s.initializedFromReply
	)
}

internal class MeshNode(
	val label: String,
	val uuid: String,
	val service: MeshService,
	val transport: FakeMeshTransport,
	val nodeDao: InMemoryNodeDao,
	val messageDao: InMemoryMessageDao,
	val keyStore: InMemoryKeyStore
)

internal data class PacketTrace(
	val fromUuid: String,
	val toUuid: String,
	val senderEndpointId: String,
	val receiverEndpointId: String,
	val bytes: ByteArray,
	val outerType: PayloadType?,
	val floodPacketId: Long?,
	val floodTtl: Byte?,
	val innerType: PayloadType?,
	val innerBody: ByteArray?
)

internal sealed interface InterceptAction {
	data object Deliver : InterceptAction
	data object Drop : InterceptAction
	data class Delay(val delayMs: Long) : InterceptAction
	data object Hold : InterceptAction
	data class Tamper(val bytes: ByteArray) : InterceptAction
}

internal class FakeMeshTransport(
	private val network: FakeMeshNetwork,
	val ownerUuid: String
) : MeshTransport {
	@Volatile
	var advertisingCallback: ConnectionLifecycleCallback? = null
		private set

	@Volatile
	var discoveryCallback: EndpointDiscoveryCallback? = null
		private set

	val endpointLifecycleCallbacks = ConcurrentHashMap<String, ConnectionLifecycleCallback>()
	val endpointPayloadCallbacks = ConcurrentHashMap<String, PayloadCallback>()
	val rejectedEndpoints = CopyOnWriteArrayList<String>()
	val requestedEndpoints = CopyOnWriteArrayList<String>()

	@Volatile
	var nextRequestConnectionFailure: Exception? = null
	val queuedRequestConnectionFailures = ConcurrentLinkedQueue<Exception>()

	override fun sendPayload(endpointId: String, payload: Payload): Task<Void> {
		val bytes = payload.asBytes() ?: return Tasks.forResult(null)
		network.routePacket(ownerUuid, endpointId, bytes)
		return Tasks.forResult(null)
	}

	override fun disconnectFromEndpoint(endpointId: String) {
		network.disconnectEndpoint(ownerUuid, endpointId)
	}

	override fun acceptConnection(endpointId: String, payloadCallback: PayloadCallback): Task<Void> {
		endpointPayloadCallbacks[endpointId] = payloadCallback
		network.onConnectionAccepted(ownerUuid, endpointId)
		return Tasks.forResult(null)
	}

	override fun rejectConnection(endpointId: String): Task<Void> {
		rejectedEndpoints.add(endpointId)
		network.onConnectionRejected(ownerUuid, endpointId)
		return Tasks.forResult(null)
	}

	override fun requestConnection(
		name: String,
		endpointId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback
	): Task<Void> {
		requestedEndpoints.add(endpointId)
		val failure = nextRequestConnectionFailure?.also { nextRequestConnectionFailure = null }
			?: queuedRequestConnectionFailures.poll()
		if (failure != null) {
			return Tasks.forException(failure)
		}
		endpointLifecycleCallbacks[endpointId] = connectionLifecycleCallback
		network.onConnectionRequested(ownerUuid, endpointId, name)
		return Tasks.forResult(null)
	}

	override fun startAdvertising(
		name: String,
		serviceId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback,
		options: AdvertisingOptions
	): Task<Void> {
		advertisingCallback = connectionLifecycleCallback
		return Tasks.forResult(null)
	}

	override fun startDiscovery(
		serviceId: String,
		endpointDiscoveryCallback: EndpointDiscoveryCallback,
		options: DiscoveryOptions
	): Task<Void> {
		discoveryCallback = endpointDiscoveryCallback
		return Tasks.forResult(null)
	}

	override fun stopAdvertising() {
		advertisingCallback = null
	}

	override fun stopDiscovery() {
		discoveryCallback = null
	}

	override fun stopAllEndpoints() {
		endpointLifecycleCallbacks.clear()
		endpointPayloadCallbacks.clear()
	}
}

internal class FakeMeshNetwork {
	private data class PeerLink(
		val peerNode: MeshNode,
		val peerEndpointId: String
	)

	private data class PendingHandshake(
		val nodeA: MeshNode,
		val epAB: String,
		val nodeB: MeshNode,
		val epBA: String,
		var acceptedA: Boolean = false,
		var acceptedB: Boolean = false,
		val bothConnectedLatch: CountDownLatch = CountDownLatch(1)
	)

	data class HeldPacket(
		val targetNode: MeshNode,
		val receiverEndpointId: String,
		val bytes: ByteArray
	)

	private val nodesByUuid = ConcurrentHashMap<String, MeshNode>()
	private val links = ConcurrentHashMap<String, PeerLink>() // key = "$ownerUuid:$localEndpointId"
	private val handshakes = ConcurrentHashMap<String, PendingHandshake>()
	private val executor: ScheduledExecutorService = Executors.newScheduledThreadPool(4)
	private val interceptorLock = Any()

	@Volatile
	var packetInterceptor: (PacketTrace) -> InterceptAction = { InterceptAction.Deliver }

	val traces = CopyOnWriteArrayList<PacketTrace>()
	val heldPackets = CopyOnWriteArrayList<HeldPacket>()
	private val pendingDeliveries = AtomicInteger(0)

	fun createNode(label: String, uuid: String): MeshNode {
		val nodeDao = InMemoryNodeDao()
		val messageDao = InMemoryMessageDao()
		val keyStore = InMemoryKeyStore()
		val transport = FakeMeshTransport(this, uuid)
		val service = Robolectric.buildService(MeshService::class.java).get()
		service.initForTest(
			uuid = uuid,
			displayName = label,
			transport = transport,
			nodeDao = nodeDao,
			messageDao = messageDao,
			keyStore = keyStore
		)
		val node = MeshNode(label, uuid, service, transport, nodeDao, messageDao, keyStore)
		nodesByUuid[uuid] = node
		service.startMesh()
		return node
	}

	suspend fun markVerifiedPair(a: MeshNode, b: MeshNode, trustStatus: String = "VerifiedSAS") {
		a.nodeDao.insertNode(
			NodeEntity(
				nodeId = b.uuid,
				displayName = b.label,
				publicKey = b.keyStore.publicKeyBase64,
				trustStatus = trustStatus
			)
		)
		b.nodeDao.insertNode(
			NodeEntity(
				nodeId = a.uuid,
				displayName = a.label,
				publicKey = a.keyStore.publicKeyBase64,
				trustStatus = trustStatus
			)
		)
		awaitUntil { a.service.isNodeVerified(b.uuid) && b.service.isNodeVerified(a.uuid) }
	}

	@Suppress("DEPRECATION")
	fun simulateSingleDiscovery(discoverer: MeshNode, target: MeshNode) {
		val epDiscoverer = "ep-${discoverer.label}-to-${target.label}"
		val epTarget = "ep-${target.label}-to-${discoverer.label}"
		val keyDiscoverer = "${discoverer.uuid}:$epDiscoverer"
		val keyTarget = "${target.uuid}:$epTarget"
		links[keyDiscoverer] = PeerLink(target, epTarget)
		links[keyTarget] = PeerLink(discoverer, epDiscoverer)

		val handshake = PendingHandshake(discoverer, epDiscoverer, target, epTarget)
		handshakes[keyDiscoverer] = handshake
		handshakes[keyTarget] = handshake

		discoverer.transport.discoveryCallback?.onEndpointFound(
			epDiscoverer,
			DiscoveredEndpointInfo("com.nkminion.nodus.MeshService", target.uuid)
		)
	}

	@Suppress("DEPRECATION")
	fun connectAndAwait(a: MeshNode, b: MeshNode, expectAuthenticated: Boolean) {
		val epAB = "ep-${a.label}-to-${b.label}"
		val epBA = "ep-${b.label}-to-${a.label}"
		val keyAB = "${a.uuid}:$epAB"
		val keyBA = "${b.uuid}:$epBA"
		links[keyAB] = PeerLink(b, epBA)
		links[keyBA] = PeerLink(a, epAB)

		val handshake = PendingHandshake(a, epAB, b, epBA)
		handshakes[keyAB] = handshake
		handshakes[keyBA] = handshake

		a.transport.discoveryCallback?.onEndpointFound(epAB, DiscoveredEndpointInfo("com.nkminion.nodus.MeshService", b.uuid))
		b.transport.discoveryCallback?.onEndpointFound(epBA, DiscoveredEndpointInfo("com.nkminion.nodus.MeshService", a.uuid))

		if (expectAuthenticated) {
			try {
				awaitUntil {
					a.service.isEndpointAuthenticated(epAB) && b.service.isEndpointAuthenticated(epBA)
				}
			} catch (e: AssertionError) {
				val linkTraces = traces.filter {
					(it.fromUuid == a.uuid && it.toUuid == b.uuid) || (it.fromUuid == b.uuid && it.toUuid == a.uuid)
				}.joinToString { "${it.fromUuid.takeLast(2)}->${it.toUuid.takeLast(2)}:${it.outerType}" }
				throw AssertionError(
					"Auth timeout between ${a.label} and ${b.label}: " +
						"aConn=${a.service.connectedEndpointFor(b.uuid)}, bConn=${b.service.connectedEndpointFor(a.uuid)}, " +
						"aAuth=${a.service.isEndpointAuthenticated(epAB)}, bAuth=${b.service.isEndpointAuthenticated(epBA)}, " +
						"aVerB=${a.service.isNodeVerified(b.uuid)}, bVerA=${b.service.isNodeVerified(a.uuid)}, " +
						"traces=[$linkTraces]",
					e
				)
			}
		} else {
			awaitUntil {
				a.service.connectedEndpointFor(b.uuid) != null && b.service.connectedEndpointFor(a.uuid) != null
			}
		}
	}

	@Suppress("DEPRECATION")
	internal fun onConnectionRequested(requesterUuid: String, requesterEndpointId: String, requesterName: String) {
		val link = links["$requesterUuid:$requesterEndpointId"] ?: return
		val requester = nodesByUuid[requesterUuid] ?: return
		val peer = link.peerNode

		val reqCb = requester.transport.endpointLifecycleCallbacks[requesterEndpointId]
			?: requester.transport.advertisingCallback
		val peerCb = peer.transport.advertisingCallback
			?: peer.transport.endpointLifecycleCallbacks[link.peerEndpointId]

		requester.transport.endpointLifecycleCallbacks[requesterEndpointId] = reqCb ?: return
		peer.transport.endpointLifecycleCallbacks[link.peerEndpointId] = peerCb ?: return

		val authToken = "auth-${minOf(requester.uuid, peer.uuid)}-${maxOf(requester.uuid, peer.uuid)}"
		reqCb.onConnectionInitiated(
			requesterEndpointId,
			ConnectionInfo(peer.uuid, authToken, false)
		)
		peerCb.onConnectionInitiated(
			link.peerEndpointId,
			ConnectionInfo(requesterName, authToken, true)
		)
	}

	@Suppress("DEPRECATION")
	internal fun onConnectionAccepted(ownerUuid: String, endpointId: String) {
		val handshake = handshakes["$ownerUuid:$endpointId"] ?: return
		val completeNow = synchronized(handshake) {
			if (ownerUuid == handshake.nodeA.uuid && endpointId == handshake.epAB) {
				handshake.acceptedA = true
			} else if (ownerUuid == handshake.nodeB.uuid && endpointId == handshake.epBA) {
				handshake.acceptedB = true
			}
			handshake.acceptedA && handshake.acceptedB
		}
		if (completeNow) {
			try {
				val success = ConnectionResolution(Status.RESULT_SUCCESS)
				handshake.nodeA.transport.endpointLifecycleCallbacks[handshake.epAB]
					?.onConnectionResult(handshake.epAB, success)
				handshake.nodeB.transport.endpointLifecycleCallbacks[handshake.epBA]
					?.onConnectionResult(handshake.epBA, success)
			} finally {
				handshake.bothConnectedLatch.countDown()
			}
		}
	}

	internal fun onConnectionRejected(ownerUuid: String, endpointId: String) {
		handshakes.remove("$ownerUuid:$endpointId")
	}

	internal fun disconnectEndpoint(ownerUuid: String, endpointId: String) {
		val link = links.remove("$ownerUuid:$endpointId") ?: return
		links.remove("${link.peerNode.uuid}:${link.peerEndpointId}")
		nodesByUuid[ownerUuid]?.transport?.endpointLifecycleCallbacks?.get(endpointId)?.onDisconnected(endpointId)
		link.peerNode.transport.endpointLifecycleCallbacks[link.peerEndpointId]?.onDisconnected(link.peerEndpointId)
	}

	internal fun routePacket(fromUuid: String, senderEndpointId: String, bytes: ByteArray) {
		val link = links["$fromUuid:$senderEndpointId"] ?: return
		val trace = parseTrace(fromUuid, link.peerNode.uuid, senderEndpointId, link.peerEndpointId, bytes)
		traces.add(trace)

		val action = synchronized(interceptorLock) { packetInterceptor(trace) }
		when (action) {
			InterceptAction.Deliver -> scheduleDelivery(link.peerNode, link.peerEndpointId, bytes.copyOf(), 0L)
			InterceptAction.Drop -> Unit
			is InterceptAction.Delay -> scheduleDelivery(link.peerNode, link.peerEndpointId, bytes.copyOf(), action.delayMs)
			InterceptAction.Hold -> heldPackets.add(HeldPacket(link.peerNode, link.peerEndpointId, bytes.copyOf()))
			is InterceptAction.Tamper -> scheduleDelivery(link.peerNode, link.peerEndpointId, action.bytes, 0L)
		}
	}

	fun injectRawEnvelope(from: MeshNode, to: MeshNode, envelopeBytes: ByteArray) {
		val epOnReceiver = "${to.uuid}:${from.label}-to-${to.label}"
		val receiverEp = links.entries.firstOrNull { (k, v) ->
			k.startsWith("${to.uuid}:") && v.peerNode.uuid == from.uuid
		}?.key?.substringAfter(':') ?: error("No link from ${from.label} to ${to.label} ($epOnReceiver)")
		scheduleDelivery(to, receiverEp, envelopeBytes.copyOf(), 0L)
	}

	fun releaseHeldPacket(index: Int = 0) {
		val pkt = heldPackets.removeAt(index)
		scheduleDelivery(pkt.targetNode, pkt.receiverEndpointId, pkt.bytes, 0L)
	}

	private fun scheduleDelivery(target: MeshNode, receiverEndpointId: String, bytes: ByteArray, delayMs: Long) {
		val latch = handshakes["${target.uuid}:$receiverEndpointId"]?.bothConnectedLatch
		pendingDeliveries.incrementAndGet()
		executor.schedule({
			try {
				latch?.await(5, TimeUnit.SECONDS)
				target.transport.endpointPayloadCallbacks[receiverEndpointId]
					?.onPayloadReceived(receiverEndpointId, Payload.fromBytes(bytes))
			} finally {
				pendingDeliveries.decrementAndGet()
			}
		}, delayMs, TimeUnit.MILLISECONDS)
	}

	fun hasInFlightDeliveries(): Boolean = pendingDeliveries.get() > 0

	fun shutDown() {
		nodesByUuid.values.forEach { it.service.onDestroy() }
		nodesByUuid.clear()
		links.clear()
		handshakes.clear()
		heldPackets.clear()
		traces.clear()
		executor.shutdownNow()
	}

	private fun parseTrace(
		fromUuid: String,
		toUuid: String,
		senderEp: String,
		receiverEp: String,
		bytes: ByteArray
	): PacketTrace {
		val outerType = bytes.firstOrNull()?.let { PayloadType.fromByte(it) }
		if (outerType == PayloadType.FloodEnvelope && bytes.size >= 11) {
			val buf = ByteBuffer.wrap(bytes, 1, bytes.size - 1)
			val packetId = buf.long
			val ttl = buf.get()
			val inner = ByteArray(buf.remaining()).also { buf.get(it) }
			val innerType = inner.firstOrNull()?.let { PayloadType.fromByte(it) }
			val innerBody = if (inner.size > 1) inner.copyOfRange(1, inner.size) else ByteArray(0)
			return PacketTrace(fromUuid, toUuid, senderEp, receiverEp, bytes.copyOf(), outerType, packetId, ttl, innerType, innerBody)
		}
		return PacketTrace(fromUuid, toUuid, senderEp, receiverEp, bytes.copyOf(), outerType, null, null, null, null)
	}
}

internal fun awaitUntil(timeoutMs: Long = 6000L, condition: () -> Boolean) {
	val deadline = System.currentTimeMillis() + timeoutMs
	while (System.currentTimeMillis() < deadline) {
		if (condition()) return
		Thread.sleep(15)
	}
	if (!condition()) {
		throw AssertionError("Condition was not satisfied within ${timeoutMs}ms")
	}
}

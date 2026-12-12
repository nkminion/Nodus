package com.nkminion.nodus.service

import android.os.Looper
import android.util.Log
import com.google.android.gms.nearby.connection.Payload
import com.nkminion.nodus.crypto.CryptoManager
import com.nkminion.nodus.data.PayloadType
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.entity.MessageEntity
import com.nkminion.nodus.entity.NodeEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshSecurityTest {

	private lateinit var network: FakeMeshNetwork

	@Before
	fun setUp() {
		Dispatchers.setMain(Dispatchers.Unconfined)
		MeshService.resetQuitState()
		PeerRepository.clearAll()
		PeerRepository.activeChatPeerUuid = null
		ShadowLog.clear()
		network = FakeMeshNetwork()
	}

	@After
	fun tearDown() {
		network.shutDown()
		shadowOf(Looper.getMainLooper()).idle()
		PeerRepository.clearAll()
		PeerRepository.activeChatPeerUuid = null
		MeshService.resetQuitState()
		Dispatchers.resetMain()
	}

	private fun seedRatchetPair(a: MeshNode, b: MeshNode) {
		val ephA = CryptoManager.generateEcKeyPair()
		val ephB = CryptoManager.generateEcKeyPair()
		val secretA = CryptoManager.deriveSharedSecret(ephA.private, ephB.public.encoded)
		val secretB = CryptoManager.deriveSharedSecret(ephB.private, ephA.public.encoded)
		a.keyStore.storeRatchetState(
			b.uuid,
			CryptoManager.initRatchetSymmetric(secretA, ephA, ephB.public.encoded, a.uuid < b.uuid)
		)
		b.keyStore.storeRatchetState(
			a.uuid,
			CryptoManager.initRatchetSymmetric(secretB, ephB, ephA.public.encoded, b.uuid < a.uuid)
		)
	}

	@Test
	fun mutualVerifyRequest_rejectsInvalidSigStaleTimestampUntrustedRequesterAndUntrustedTarget() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000401")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000402")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000403")
		val untrustedReq = network.createNode("UntrustedReq", "00000000-0000-0000-0000-000000000404")
		val untrustedTarget = network.createNode("UntrustedTarget", "00000000-0000-0000-0000-000000000405")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		b.nodeDao.insertNode(
			NodeEntity(
				nodeId = untrustedReq.uuid,
				displayName = "UntrustedReq",
				publicKey = untrustedReq.keyStore.publicKeyBase64,
				trustStatus = "Untrusted"
			)
		)
		b.nodeDao.insertNode(
			NodeEntity(
				nodeId = untrustedTarget.uuid,
				displayName = "UntrustedTarget",
				publicKey = untrustedTarget.keyStore.publicKeyBase64,
				trustStatus = "Untrusted"
			)
		)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		val cbOnB = b.transport.endpointPayloadCallbacks[epBA]!!
		val rng = SecureRandom()
		val baseTs = System.currentTimeMillis() + 100
		network.traces.clear()

		// 1. Invalid signature -> bridge refuses to vouch
		val badSigReq = TestPacketBuilders.buildSignedMutualVerifyRequest(a.uuid, c.uuid, baseTs, b.keyStore)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, badSigReq)))

		// 2. Untrusted requester (even validly signed by untrustedReq) -> bridge refuses to vouch
		val untrustedReqPkt = TestPacketBuilders.buildSignedMutualVerifyRequest(
			untrustedReq.uuid,
			c.uuid,
			baseTs + 1,
			untrustedReq.keyStore
		)
		cbOnB.onPayloadReceived(
			epBA,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, untrustedReqPkt))
		)

		// 3. Untrusted target -> bridge refuses to vouch
		val untrustedTargetPkt = TestPacketBuilders.buildSignedMutualVerifyRequest(
			a.uuid,
			untrustedTarget.uuid,
			baseTs + 2,
			a.keyStore
		)
		cbOnB.onPayloadReceived(
			epBA,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, untrustedTargetPkt))
		)

		Thread.sleep(750) // > 600ms bridge vouch delay
		awaitUntil { !network.hasInFlightDeliveries() }
		assertTrue(network.traces.none { it.innerType == PayloadType.MutualVerifyResponse })

		// 4. Valid request at baseTs + 10 -> bridge emits 1 MutualVerifyResponse
		val validTs = baseTs + 10
		val validReq = TestPacketBuilders.buildSignedMutualVerifyRequest(a.uuid, c.uuid, validTs, a.keyStore)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, validReq)))
		awaitUntil(timeoutMs = 2000L) {
			network.traces.count {
				it.fromUuid == b.uuid && it.toUuid == a.uuid && it.innerType == PayloadType.MutualVerifyResponse
			} == 1
		}

		// 5. Replayed (== validTs) and stale (< validTs) requests -> bridge refuses second vouch
		network.traces.clear()
		val replayedReq = TestPacketBuilders.buildSignedMutualVerifyRequest(a.uuid, c.uuid, validTs, a.keyStore)
		val staleReq = TestPacketBuilders.buildSignedMutualVerifyRequest(a.uuid, c.uuid, validTs - 5, a.keyStore)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, replayedReq)))
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, staleReq)))

		Thread.sleep(750)
		awaitUntil { !network.hasInFlightDeliveries() }
		assertTrue(network.traces.none { it.innerType == PayloadType.MutualVerifyResponse })
	}

	@Test
	fun mutualVerifyResponse_rejectsInvalidBridgeSigUntrustedBridgeStaleTimestampMalformedKeyAndUnsolicited() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000411")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000412")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000413")
		val untrustedBridge = network.createNode("UntrustedBridge", "00000000-0000-0000-0000-000000000414")
		val otherRequester = network.createNode("OtherReq", "00000000-0000-0000-0000-000000000415")

		network.markVerifiedPair(a, b)
		a.nodeDao.insertNode(
			NodeEntity(
				nodeId = untrustedBridge.uuid,
				displayName = "UntrustedBridge",
				publicKey = untrustedBridge.keyStore.publicKeyBase64,
				trustStatus = "Untrusted"
			)
		)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val cbOnA = a.transport.endpointPayloadCallbacks[epAB]!!
		val rng = SecureRandom()
		val now = System.currentTimeMillis()

		// 1. Unsolicited MutualVerifyResponse (no pending request for c.uuid) -> rejected
		val unsolicited = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = a.uuid,
			bridgeUuid = b.uuid,
			targetUuid = c.uuid,
			targetPubKeyBase64 = c.keyStore.publicKeyBase64,
			timestamp = now,
			bridgeSigner = b.keyStore
		)
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, unsolicited)))
		Thread.sleep(60)
		assertNull(a.nodeDao.getNodeById(c.uuid))

		// Open pendingMutualVerifications[c.uuid] on A (B does not know C, so B won't auto-vouch)
		a.service.verifyPeer(c.uuid)

		// 2. Malformed / non-EC public key (invalid base64, non-EC raw bytes, whitespace base64) -> rejected
		val nonEcBytesB64 = Base64.getEncoder().encodeToString(ByteArray(32) { 0x42 })
		val badKeyStrings = listOf("not!valid!base64", nonEcBytesB64, " ${c.keyStore.publicKeyBase64}")
		for ((idx, badKey) in badKeyStrings.withIndex()) {
			val pkt = TestPacketBuilders.buildSignedMutualVerifyResponse(
				requesterUuid = a.uuid,
				bridgeUuid = b.uuid,
				targetUuid = c.uuid,
				targetPubKeyBase64 = badKey,
				timestamp = now + 1 + idx,
				bridgeSigner = b.keyStore
			)
			cbOnA.onPayloadReceived(epAB, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, pkt)))
		}

		// 3. Untrusted bridge -> rejected
		val untrustedBridgePkt = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = a.uuid,
			bridgeUuid = untrustedBridge.uuid,
			targetUuid = c.uuid,
			targetPubKeyBase64 = c.keyStore.publicKeyBase64,
			timestamp = now + 10,
			bridgeSigner = untrustedBridge.keyStore
		)
		cbOnA.onPayloadReceived(
			epAB,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, untrustedBridgePkt))
		)

		// 4. Invalid bridge signature -> rejected
		val validResp = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = a.uuid,
			bridgeUuid = b.uuid,
			targetUuid = c.uuid,
			targetPubKeyBase64 = c.keyStore.publicKeyBase64,
			timestamp = now + 20,
			bridgeSigner = b.keyStore
		)
		val badSigResp = validResp.copyOf().apply {
			this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
		}
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, badSigResp)))

		// 5. Stale non-positive timestamp (ts = 0L <= prevRespTs = 0L) -> rejected even with valid pending request
		val staleZeroTsResp = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = a.uuid,
			bridgeUuid = b.uuid,
			targetUuid = c.uuid,
			targetPubKeyBase64 = c.keyStore.publicKeyBase64,
			timestamp = 0L,
			bridgeSigner = b.keyStore
		)
		cbOnA.onPayloadReceived(
			epAB,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, staleZeroTsResp))
		)

		Thread.sleep(100)
		assertNull(a.nodeDao.getNodeById(c.uuid))
		assertFalse(a.service.isNodeVerified(c.uuid))

		// 6. Replayed/older positive timestamp when target node receives MutualVerifyResponse -> only first triggers reciprocation
		val d = network.createNode("Dave", "00000000-0000-0000-0000-000000000416")
		network.markVerifiedPair(d, b)
		network.connectAndAwait(d, b, expectAuthenticated = true)
		d.service.mutualVerifyFallbackMs = 150L
		val epDB = d.service.connectedEndpointFor(b.uuid)!!
		val cbOnD = d.transport.endpointPayloadCallbacks[epDB]!!

		network.traces.clear()
		val tsPositive = now + 500
		val targetResp1 = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = otherRequester.uuid,
			bridgeUuid = b.uuid,
			targetUuid = d.uuid,
			targetPubKeyBase64 = d.keyStore.publicKeyBase64,
			timestamp = tsPositive,
			bridgeSigner = b.keyStore
		)
		val targetRespReplay = TestPacketBuilders.buildSignedMutualVerifyResponse(
			requesterUuid = otherRequester.uuid,
			bridgeUuid = b.uuid,
			targetUuid = d.uuid,
			targetPubKeyBase64 = d.keyStore.publicKeyBase64,
			timestamp = tsPositive - 1,
			bridgeSigner = b.keyStore
		)
		cbOnD.onPayloadReceived(
			epDB,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, targetResp1))
		)
		awaitUntil(timeoutMs = 2000L) {
			network.traces.count {
				it.fromUuid == d.uuid &&
					it.innerType == PayloadType.MutualVerifyRequest &&
					String(it.innerBody!!, Charsets.UTF_8).contains(otherRequester.uuid)
			} == 1
		}
		// Wait past mutualVerifyFallbackMs so pendingMutualVerifications clears and only lastMutualRespTimestamp protects against replay
		Thread.sleep(250)
		cbOnD.onPayloadReceived(
			epDB,
			Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, targetRespReplay))
		)
		Thread.sleep(750)
		awaitUntil { !network.hasInFlightDeliveries() }

		val reciprocatedReqs = network.traces.filter {
			it.fromUuid == d.uuid &&
				it.innerType == PayloadType.MutualVerifyRequest &&
				String(it.innerBody!!, Charsets.UTF_8).contains(otherRequester.uuid)
		}
		assertEquals(1, reciprocatedReqs.size)
	}

	@Test
	fun inboundRateLimitsAndInvalidTtls_dropExcessPacketsAndNeverRelay() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000421")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000422")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000423")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		seedRatchetPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		val cbOnB = b.transport.endpointPayloadCallbacks[epBA]!!
		val rng = SecureRandom()
		val unknown1 = "00000000-0000-0000-0000-000000000491"
		val unknown2 = "00000000-0000-0000-0000-000000000492"
		val now = System.currentTimeMillis()

		// 1. Invalid TTLs (0, -1, 5 > MAX_TTL=4) dropped and never relayed
		network.traces.clear()
		for (badTtl in listOf<Byte>(0, -1, 5)) {
			val beacon = TestPacketBuilders.buildSignedPresenceBeacon(unknown1, "BadTtl", now)
			cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), badTtl, beacon)))
		}
		Thread.sleep(60)
		assertTrue(network.traces.none { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.PresenceBeacon })
		assertEquals(0, b.service.trackedPeerCount())

		// 2. Inbound PresenceBeacon 500ms rate limit
		val b1 = TestPacketBuilders.buildSignedPresenceBeacon(unknown1, "PeerOne", now + 1)
		val b2 = TestPacketBuilders.buildSignedPresenceBeacon(unknown2, "PeerTwo", now + 2)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, b1)))
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, b2)))
		awaitUntil { PeerRepository.peers.value.any { it.uuid == unknown1 } }
		Thread.sleep(60)
		assertFalse(PeerRepository.peers.value.any { it.uuid == unknown2 })
		assertEquals(1, network.traces.count { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.PresenceBeacon })

		Thread.sleep(550)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 4, b2)))
		awaitUntil { PeerRepository.peers.value.any { it.uuid == unknown2 } }

		// 3. Inbound ChatMessage burst cap (10 / 1000ms)
		network.traces.clear()
		var senderState = a.keyStore.getRatchetState(b.uuid)!!
		val chatEnvelopes = (0..13).map { idx ->
			val msgUuid = UUID.randomUUID()
			val aad = "$msgUuid:${a.uuid}:${b.uuid}".toByteArray(Charsets.UTF_8)
			val (nextState, ct) = CryptoManager.ratchetEncrypt(senderState, "burst-$idx", aad)
			senderState = nextState
			TestPacketBuilders.buildFloodEnvelope(
				packetId = rng.nextLong(),
				ttl = 4,
				innerPayload = TestPacketBuilders.buildChatMessagePacket(msgUuid, a.uuid, b.uuid, ct)
			)
		}
		for (i in 0..12) {
			cbOnB.onPayloadReceived(epBA, Payload.fromBytes(chatEnvelopes[i]))
		}
		awaitUntil { b.messageDao.allMessages().size == 10 }
		Thread.sleep(80)
		assertEquals(10, b.messageDao.allMessages().size)
		assertEquals(10, network.traces.count { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.ChatMessage })

		// After >1000ms burst window resets, msg #13 (skipping dropped 10..12 via ratchet skip) succeeds
		Thread.sleep(1050)
		network.traces.clear()
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(chatEnvelopes[13]))
		awaitUntil {
			b.messageDao.allMessages().any { it.content == "burst-13" } &&
				network.traces.any { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.ChatAck }
		}

		// 4. Inbound control burst cap (10 / 1000ms) using ChatAck packets
		network.traces.clear()
		val ackMsgIds = (0..12).map { UUID.randomUUID() }
		val ackIdSet = ackMsgIds.map { it.toString() }.toSet()
		for ((idx, id) in ackMsgIds.withIndex()) {
			b.messageDao.insertMessage(
				MessageEntity(id.toString(), b.uuid, a.uuid, "sent-$idx", now + idx, "SENT")
			)
		}
		val ackEnvelopes = ackMsgIds.map { id ->
			TestPacketBuilders.buildFloodEnvelope(
				packetId = rng.nextLong(),
				ttl = 4,
				innerPayload = TestPacketBuilders.buildSignedChatAck(id, a.uuid, b.uuid, a.keyStore)
			)
		}
		for (env in ackEnvelopes) {
			cbOnB.onPayloadReceived(epBA, Payload.fromBytes(env))
		}
		awaitUntil { b.messageDao.allMessages().count { it.messageId in ackIdSet && it.status == "DELIVERED" } == 10 }
		Thread.sleep(80)
		assertEquals(10, b.messageDao.allMessages().count { it.messageId in ackIdSet && it.status == "DELIVERED" })
		assertEquals(10, network.traces.count { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.ChatAck })

		// After >1000ms window resets, retrying ACK #12 succeeds
		Thread.sleep(1050)
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(ackEnvelopes[12]))
		awaitUntil {
			b.messageDao.allMessages().first { it.messageId == ackMsgIds[12].toString() }.status == "DELIVERED"
		}
	}

	@Test
	fun maxTrackedPeersCap50_andStaleMultiHopEvictionPreservesDirectPeers() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000431")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000432")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val rng = SecureRandom()
		val now = System.currentTimeMillis()

		val multiHopUuids = (1..55).map { idx ->
			"00000000-0000-0000-0000-0000000010%02d".format(idx)
		}
		for ((idx, uuid) in multiHopUuids.withIndex()) {
			val beacon = TestPacketBuilders.buildSignedPresenceBeacon(uuid, "MH-$idx", now + idx)
			val env = TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 3, beacon)
			a.service.handleFloodEnvelope(epAB, env.copyOfRange(1, env.size), bypassRateLimit = true)
		}

		awaitUntil { a.service.trackedPeerCount() == 50 }
		Thread.sleep(60)
		assertEquals(50, a.service.trackedPeerCount())
		assertTrue(PeerRepository.peers.value.none { it.uuid == multiHopUuids[50] })
		assertTrue(PeerRepository.peers.value.none { it.uuid == multiHopUuids[54] })

		// Shorten stale timeout and restart beacon loop -> all 50 multi-hop peers evict, while 1-hop B remains
		a.service.stalePeerTimeoutMs = 120L
		a.service.beaconIntervalMs = 50L
		a.service.restartPresenceBeaconLoopForTest()

		awaitUntil(timeoutMs = 2000L) {
			a.service.trackedPeerCount() == 0 && PeerRepository.peers.value.none { it.hops > 1 }
		}
		val remainingDirect = PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }
		assertNotNull(remainingDirect)
		assertEquals(1, remainingDirect?.hops)
		assertTrue(remainingDirect?.isVerified == true)
	}

	@Test
	fun malformedPacketFuzzSuite_handlesEveryPayloadTypeWithoutCrashOrStateCorruption() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000441")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000442")
		val unverified = network.createNode("Unverified", "00000000-0000-0000-0000-000000000443")

		network.markVerifiedPair(a, b)
		seedRatchetPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(a, unverified, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epAU = a.service.connectedEndpointFor(unverified.uuid)!!
		val cbVerified = a.transport.endpointPayloadCallbacks[epAB]!!
		val cbUnverified = a.transport.endpointPayloadCallbacks[epAU]!!

		val baselineNodeB = a.nodeDao.getNodeById(b.uuid)!!
		val baselineRatchetB = a.keyStore.getRatchetState(b.uuid)!!
		val rng = SecureRandom()

		fun buildFuzzVariants(type: PayloadType): List<ByteArray> {
			val negLen = ByteBuffer.allocate(7).apply {
				put(type.code)
				putShort((-1).toShort())
				putInt(0x11223344)
			}.array()
			val negAfterLong = ByteBuffer.allocate(16).apply {
				put(type.code)
				putLong(123L)
				putShort((-1).toShort())
				putShort((-1).toShort())
				put(byteArrayOf(1, 2, 3))
			}.array()
			val over256 = ByteBuffer.allocate(1 + 2 + 260).apply {
				put(type.code)
				putShort(257.toShort())
				put(ByteArray(260) { 'A'.code.toByte() })
			}.array()
			val truncatedDeclared = ByteBuffer.allocate(6).apply {
				put(type.code)
				putShort(50.toShort())
				put(byteArrayOf(1, 2, 3))
			}.array()
			val trailingGarbage = ByteBuffer.allocate(64).apply {
				put(type.code)
				putLong(System.currentTimeMillis())
				putShort(0.toShort())
				putShort(0.toShort())
				put(ByteArray(51) { 0x5A })
			}.array()
			val shortHeaderTrailingGarbage = ByteBuffer.allocate(36).apply {
				put(type.code)
				put(0.toByte())
				putShort(1.toShort()); put(0x41)
				putShort(1.toShort()); put(0x42)
				putShort(1.toShort()); put(0x43)
				put(ByteArray(25) { 0x7F })
			}.array()
			return listOf(
				byteArrayOf(type.code),
				byteArrayOf(type.code, 0x00),
				byteArrayOf(type.code, 0x00, 0x10, 0x01, 0x02),
				negLen,
				negAfterLong,
				over256,
				truncatedDeclared,
				trailingGarbage,
				shortHeaderTrailingGarbage
			)
		}

		// Empty and unknown outer opcodes
		cbVerified.onPayloadReceived(epAB, Payload.fromBytes(ByteArray(0)))
		cbVerified.onPayloadReceived(epAB, Payload.fromBytes(byteArrayOf(0x7E.toByte(), 0x01, 0x02)))
		cbUnverified.onPayloadReceived(epAU, Payload.fromBytes(ByteArray(0)))

		// Fuzz every PayloadType directly and inside FloodEnvelope (via handleFloodEnvelope bypassRateLimit=true so none are skipped by rate limiter)
		for (type in PayloadType.entries) {
			for (malformed in buildFuzzVariants(type)) {
				cbVerified.onPayloadReceived(epAB, Payload.fromBytes(malformed))
				cbUnverified.onPayloadReceived(epAU, Payload.fromBytes(malformed))

				val env = TestPacketBuilders.buildFloodEnvelope(rng.nextLong(), 2, malformed)
				a.service.handleFloodEnvelope(epAB, env.copyOfRange(1, env.size), bypassRateLimit = true)
			}
		}

		// Also fuzz IdentityAnnounce body parser while A has an active SAS session with Unverified (valid MAC over truncated/garbage inner body)
		val ephU = CryptoManager.generateEcKeyPair()
		val capturedEphA = AtomicReference<ByteArray?>(null)
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == a.uuid && trace.toUuid == unverified.uuid && trace.outerType == PayloadType.KeyExchange) {
				val ephLen = ByteBuffer.wrap(trace.bytes, 2, 2).short.toInt() and 0xFFFF
				capturedEphA.set(trace.bytes.copyOfRange(4, 4 + ephLen))
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}
		a.service.startKeyExchange(epAU)
		awaitUntil { capturedEphA.get() != null && a.service.activeLocalKeyPairCount() == 1 }
		val sasSessionKey = CryptoManager.deriveSharedSecret(ephU.private, capturedEphA.get()!!)
		cbUnverified.onPayloadReceived(
			epAU,
			Payload.fromBytes(
				TestPacketBuilders.buildSignedKeyExchange(
					senderUuid = unverified.uuid,
					targetUuid = a.uuid,
					signerKeyPair = unverified.keyStore.identityKeyPair,
					isReply = true,
					ephPubBytes = ephU.public.encoded
				)
			)
		)
		awaitUntil { PeerRepository.activeSasVerification.value?.peerUuid == unverified.uuid }

		val malformedInnerBodies = listOf(
			ByteBuffer.allocate(6).apply { putShort(100); putInt(1) }.array(), // pubKeyLen > remaining
			ByteBuffer.allocate(6).apply { putShort(0); putShort(100); putShort(1) }.array(), // nameLen > remaining
			ByteBuffer.allocate(12).apply { putShort(1); put(1); putShort(1); put(2); putInt(999) }.array() // trailing garbage
		)
		for (inner in malformedInnerBodies) {
			val mac = CryptoManager.computeSessionMac(sasSessionKey, inner)
			cbUnverified.onPayloadReceived(
				epAU,
				Payload.fromBytes(byteArrayOf(PayloadType.IdentityAnnounce.code) + inner + mac)
			)
		}
		a.service.rejectSasVerification(unverified.uuid, epAU)

		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }
		shadowOf(Looper.getMainLooper()).idle()

		val uncaughtLogs = ShadowLog.getLogsForTag("MeshService").filter {
			it.type == Log.ERROR && it.msg.contains("Uncaught coroutine exception")
		}
		assertTrue("Unexpected uncaught coroutine exceptions: $uncaughtLogs", uncaughtLogs.isEmpty())
		assertEquals(baselineNodeB, a.nodeDao.getNodeById(b.uuid))
		assertEquals(baselineRatchetB, a.keyStore.getRatchetState(b.uuid))

		// Verify genuine traffic between A and B still works cleanly after fuzzing
		network.packetInterceptor = { InterceptAction.Deliver }
		a.service.sendEncryptedMessage(b.uuid, "post-fuzz-ok")
		awaitUntil { b.messageDao.allMessages().any { it.content == "post-fuzz-ok" } }
		awaitUntil { a.messageDao.allMessages().any { it.content == "post-fuzz-ok" && it.status == "DELIVERED" } }
	}
}

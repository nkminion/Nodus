package com.nkminion.nodus.service

import android.content.Intent
import android.os.Looper
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.Status
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.Payload
import com.nkminion.nodus.crypto.CryptoManager
import com.nkminion.nodus.data.PayloadType
import com.nkminion.nodus.data.PeerRepository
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
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshRoutingTest {

	private lateinit var network: FakeMeshNetwork

	@Before
	fun setUp() {
		Dispatchers.setMain(Dispatchers.Unconfined)
		MeshService.resetQuitState()
		PeerRepository.clearAll()
		PeerRepository.activeChatPeerUuid = null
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
		val stateA = CryptoManager.initRatchetSymmetric(
			sharedSecret = secretA,
			myInitialEcdhKeyPair = ephA,
			peerInitialEcdhPub = ephB.public.encoded,
			isLexicographicallySmaller = a.uuid < b.uuid
		)
		val stateB = CryptoManager.initRatchetSymmetric(
			sharedSecret = secretB,
			myInitialEcdhKeyPair = ephB,
			peerInitialEcdhPub = ephA.public.encoded,
			isLexicographicallySmaller = b.uuid < a.uuid
		)
		assertTrue(a.keyStore.storeRatchetState(b.uuid, stateA))
		assertTrue(b.keyStore.storeRatchetState(a.uuid, stateB))
	}

	private fun buildSignedBeacon(sender: MeshNode, timestamp: Long = System.currentTimeMillis()): ByteArray {
		val uuidBytes = sender.uuid.toByteArray(Charsets.UTF_8)
		val nameBytes = sender.label.toByteArray(Charsets.UTF_8)
		val sig = sender.keyStore.signData("${sender.uuid}:${sender.label}:$timestamp".toByteArray(Charsets.UTF_8))
		return ByteBuffer.allocate(1 + 8 + 2 + uuidBytes.size + 2 + nameBytes.size + 2 + sig.size).apply {
			put(PayloadType.PresenceBeacon.code)
			putLong(timestamp)
			putShort(uuidBytes.size.toShort())
			put(uuidBytes)
			putShort(nameBytes.size.toShort())
			put(nameBytes)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
	}

	private fun buildFloodEnvelope(packetId: Long, ttl: Byte, innerPayload: ByteArray): ByteArray =
		ByteBuffer.allocate(1 + 8 + 1 + innerPayload.size).apply {
			put(PayloadType.FloodEnvelope.code)
			putLong(packetId)
			put(ttl)
			put(innerPayload)
		}.array()

	@Test
	fun lineTopology_respectsMaxTtl4_deliversUpTo4HopsAndDropsBeforeHop5() = runBlocking {
		val nodes = listOf("A", "B", "C", "D", "E", "F").mapIndexed { idx, label ->
			network.createNode(label, "00000000-0000-0000-0000-00000000000${idx + 1}")
		}
		val a = nodes[0]
		val b = nodes[1]
		val c = nodes[2]
		val d = nodes[3]
		val e = nodes[4]
		val f = nodes[5]
		nodes.zipWithNext().forEach { (left, right) ->
			network.markVerifiedPair(left, right)
			network.connectAndAwait(left, right, expectAuthenticated = true)
		}

		// Verify PresenceBeacon stops at E (4 hops, ttl=1) and never reaches F (hop 5)
		val beacon = buildSignedBeacon(a)
		assertTrue(a.service.broadcastFlood(beacon, bypassRateLimit = true))

		awaitUntil {
			network.traces.any {
				it.fromUuid == d.uuid && it.toUuid == e.uuid && it.innerType == PayloadType.PresenceBeacon
			}
		}
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		val beaconTraces = network.traces.filter { it.innerType == PayloadType.PresenceBeacon }
		assertEquals(4, beaconTraces.first { it.fromUuid == a.uuid && it.toUuid == b.uuid }.floodTtl?.toInt())
		assertEquals(3, beaconTraces.first { it.fromUuid == b.uuid && it.toUuid == c.uuid }.floodTtl?.toInt())
		assertEquals(2, beaconTraces.first { it.fromUuid == c.uuid && it.toUuid == d.uuid }.floodTtl?.toInt())
		assertEquals(1, beaconTraces.first { it.fromUuid == d.uuid && it.toUuid == e.uuid }.floodTtl?.toInt())
		assertTrue(
			"PresenceBeacon must not cross from E to F at hop 5",
			beaconTraces.none { it.toUuid == f.uuid }
		)

		// Also verify end-to-end ChatMessage + ChatAck across 4 hops (A <-> E) vs dropped before F (hop 5)
		network.markVerifiedPair(a, e, trustStatus = "VerifiedMutual")
		network.markVerifiedPair(a, f, trustStatus = "VerifiedMutual")
		seedRatchetPair(a, e)
		seedRatchetPair(a, f)

		a.service.sendEncryptedMessage(e.uuid, "four-hop-ok")
		awaitUntil { e.messageDao.allMessages().any { it.content == "four-hop-ok" } }
		awaitUntil { a.messageDao.allMessages().any { it.content == "four-hop-ok" && it.status == "DELIVERED" } }

		Thread.sleep(550) // respect RATE_LIMIT_MS (500ms) on node A
		a.service.sendEncryptedMessage(f.uuid, "five-hop-dropped")
		awaitUntil {
			network.traces.any {
				it.fromUuid == d.uuid && it.toUuid == e.uuid &&
					it.innerType == PayloadType.ChatMessage && it.floodTtl == 1.toByte()
			}
		}
		Thread.sleep(200)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertTrue(
			"ChatMessage must never be relayed from E to F (hop 5)",
			network.traces.none { it.toUuid == f.uuid && it.innerType == PayloadType.ChatMessage }
		)
		assertTrue(f.messageDao.allMessages().isEmpty())
	}

	@Test
	fun diamondTopology_deduplicatesFloodPacketAndMessageIdsWithoutStorm() = runBlocking {
		val a = network.createNode("A", "00000000-0000-0000-0000-000000000011")
		val b = network.createNode("B", "00000000-0000-0000-0000-000000000012")
		val c = network.createNode("C", "00000000-0000-0000-0000-000000000013")
		val d = network.createNode("D", "00000000-0000-0000-0000-000000000014")

		listOf(a to b, a to c, b to d, c to d).forEach { (left, right) ->
			network.markVerifiedPair(left, right)
			network.connectAndAwait(left, right, expectAuthenticated = true)
		}
		network.markVerifiedPair(a, d, trustStatus = "VerifiedMutual")
		seedRatchetPair(a, d)

		// Delay B -> D by 100ms so C -> D reliably arrives first and delayed B -> D tests seenPacketIds dedup
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == d.uuid && trace.innerType == PayloadType.ChatMessage) {
				InterceptAction.Delay(100)
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.sendEncryptedMessage(d.uuid, "diamond-msg")
		awaitUntil { d.messageDao.allMessages().any { it.content == "diamond-msg" } }
		awaitUntil { a.messageDao.allMessages().any { it.content == "diamond-msg" && it.status == "DELIVERED" } }
		// Wait for delayed B -> D copy to arrive and be deduplicated
		awaitUntil {
			network.traces.any {
				it.fromUuid == b.uuid && it.toUuid == d.uuid && it.innerType == PayloadType.ChatMessage
			} && !network.hasInFlightDeliveries()
		}
		Thread.sleep(100)

		val chatTraces = network.traces.filter { it.innerType == PayloadType.ChatMessage }
		val packetIds = chatTraces.mapNotNull { it.floodPacketId }.distinct()
		assertEquals(1, packetIds.size)
		assertTrue(chatTraces.any { it.fromUuid == b.uuid && it.toUuid == d.uuid })
		assertTrue(chatTraces.any { it.fromUuid == c.uuid && it.toUuid == d.uuid })
		// Bounded flood: at most A->B, A->C, B->D, C->D, plus 1 first-arrival relay from D to the other branch
		assertTrue("Unexpected broadcast storm: ${chatTraces.size} traces", chatTraces.size <= 5)
		assertEquals(1, d.messageDao.allMessages().size)

		// Also verify seenMessageIds rejects duplicate ChatMessage payload even under a brand-new flood packetId
		val firstToD = chatTraces.first { it.toUuid == d.uuid }
		val dupEnvelope = buildFloodEnvelope(
			packetId = SecureRandom().nextLong(),
			ttl = 4,
			innerPayload = byteArrayOf(PayloadType.ChatMessage.code) + firstToD.innerBody!!
		)
		val ratchetBeforeDup = d.keyStore.getRatchetState(a.uuid)
		assertNotNull(ratchetBeforeDup)
		network.injectRawEnvelope(b, d, dupEnvelope)
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertEquals(1, d.messageDao.allMessages().size)
		assertEquals(ratchetBeforeDup?.recvCount, d.keyStore.getRatchetState(a.uuid)?.recvCount)
	}

	@Test
	fun verifiedOnlyRelaying_isolatesUnverifiedNeighborInBothDirections() = runBlocking {
		val a = network.createNode("A", "00000000-0000-0000-0000-000000000021")
		val b = network.createNode("B", "00000000-0000-0000-0000-000000000022")
		val c = network.createNode("C", "00000000-0000-0000-0000-000000000023")

		// A <-> B is unverified (connected for SAS only); B <-> C is VerifiedSAS
		network.connectAndAwait(a, b, expectAuthenticated = false)
		network.markVerifiedPair(b, c)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		assertFalse(a.service.isEndpointAuthenticated(epAB))
		assertFalse(b.service.isEndpointAuthenticated(epBA))

		// C broadcasts PresenceBeacon -> B receives it, must NOT relay to unverified A
		val beaconFromC = buildSignedBeacon(c)
		assertTrue(c.service.broadcastFlood(beaconFromC, bypassRateLimit = true))
		awaitUntil {
			network.traces.any {
				it.fromUuid == c.uuid && it.toUuid == b.uuid && it.innerType == PayloadType.PresenceBeacon
			}
		}
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertTrue(
			"Verified node B must not forward floods to unverified neighbor A",
			network.traces.none { it.toUuid == a.uuid && it.outerType == PayloadType.FloodEnvelope }
		)

		// A attempts broadcastFlood -> returns false because A has no authenticated verified neighbor
		val beaconFromA = buildSignedBeacon(a)
		assertFalse(a.service.broadcastFlood(beaconFromA, bypassRateLimit = true))

		// Even if rogue unverified A injects a raw FloodEnvelope directly into B, B must drop it and never forward to C
		val injectedFromA = buildFloodEnvelope(SecureRandom().nextLong(), ttl = 4, innerPayload = beaconFromA)
		network.injectRawEnvelope(a, b, injectedFromA)
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertTrue(
			"Verified node B must drop FloodEnvelope from unverified A and never relay to C",
			network.traces.none { it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.PresenceBeacon }
		)
		assertNull(c.nodeDao.getNodeById(a.uuid))
	}

	@Test
	fun twoHopMutualVerification_completesKeyExchangeAndBidirectionalChat() = runBlocking {
		val a = network.createNode("A", "00000000-0000-0000-0000-000000000031")
		val b = network.createNode("B", "00000000-0000-0000-0000-000000000032")
		val c = network.createNode("C", "00000000-0000-0000-0000-000000000033")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		assertNull(a.nodeDao.getNodeById(c.uuid))
		assertNull(c.nodeDao.getNodeById(a.uuid))

		// A initiates mutual verification for 2-hop peer C via bridge B
		a.service.verifyPeer(c.uuid)

		awaitUntil(timeoutMs = 8000L) {
			a.keyStore.getRatchetState(c.uuid) != null && c.keyStore.getRatchetState(a.uuid) != null
		}

		assertEquals("VerifiedMutual", a.nodeDao.getNodeById(c.uuid)?.trustStatus)
		assertEquals("VerifiedMutual", c.nodeDao.getNodeById(a.uuid)?.trustStatus)

		// Exchange encrypted messages + delivery ACKs across 2 hops
		a.service.sendEncryptedMessage(c.uuid, "hello-across-bridge")
		awaitUntil { c.messageDao.allMessages().any { it.content == "hello-across-bridge" } }
		awaitUntil { a.messageDao.allMessages().any { it.content == "hello-across-bridge" && it.status == "DELIVERED" } }

		c.service.sendEncryptedMessage(a.uuid, "ack-and-reply-across-bridge")
		awaitUntil { a.messageDao.allMessages().any { it.content == "ack-and-reply-across-bridge" } }
		awaitUntil { c.messageDao.allMessages().any { it.content == "ack-and-reply-across-bridge" && it.status == "DELIVERED" } }
	}

	@Test
	fun chaos_droppedMultiHopKeyExchangeReply_recoversWhenResponderUuidIsLarger() {
		runDroppedReplyChaosScenario(responderGreaterThanInitiator = true)
	}

	@Test
	fun chaos_droppedMultiHopKeyExchangeReply_recoversWhenResponderUuidIsSmaller() {
		runDroppedReplyChaosScenario(responderGreaterThanInitiator = false)
	}

	@Test
	fun chaos_reorderedAndTamperedPackets_deliverCleanlyAndRejectCorruption() = runBlocking {
		val a = network.createNode("A", "00000000-0000-0000-0000-000000000041")
		val b = network.createNode("B", "00000000-0000-0000-0000-000000000042")
		val c = network.createNode("C", "00000000-0000-0000-0000-000000000043")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)
		network.markVerifiedPair(a, c, trustStatus = "VerifiedMutual")
		seedRatchetPair(a, c)

		// Hold first ChatMessage from B -> C so second ChatMessage overtakes it
		val holdFirst = AtomicBoolean(true)
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid &&
				trace.toUuid == c.uuid &&
				trace.innerType == PayloadType.ChatMessage &&
				holdFirst.compareAndSet(true, false)
			) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.sendEncryptedMessage(c.uuid, "first-delayed")
		awaitUntil { network.heldPackets.size == 1 }

		Thread.sleep(550)
		a.service.sendEncryptedMessage(c.uuid, "second-arrives-first")
		awaitUntil { c.messageDao.allMessages().any { it.content == "second-arrives-first" } }

		// Release delayed first message -> decrypted via skippedKeys
		network.releaseHeldPacket(0)
		awaitUntil { c.messageDao.allMessages().any { it.content == "first-delayed" } }
		assertTrue(c.keyStore.getRatchetState(a.uuid)?.skippedKeys?.isEmpty() == true)

		// Now tamper the next ChatMessage ciphertext on link B -> C -> must be rejected cleanly
		val ratchetBeforeTamper = c.keyStore.getRatchetState(a.uuid)
		assertNotNull(ratchetBeforeTamper)
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == c.uuid && trace.innerType == PayloadType.ChatMessage) {
				val corrupted = trace.bytes.copyOf().apply {
					this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
				}
				InterceptAction.Tamper(corrupted)
			} else {
				InterceptAction.Deliver
			}
		}

		Thread.sleep(550)
		a.service.sendEncryptedMessage(c.uuid, "tampered-in-flight")
		awaitUntil {
			network.traces.any {
				it.fromUuid == b.uuid && it.toUuid == c.uuid && it.innerType == PayloadType.ChatMessage
			} && !network.hasInFlightDeliveries()
		}
		Thread.sleep(150)

		assertTrue(c.messageDao.allMessages().none { it.content == "tampered-in-flight" })
		assertEquals(ratchetBeforeTamper?.recvCount, c.keyStore.getRatchetState(a.uuid)?.recvCount)
	}

	private fun runDroppedReplyChaosScenario(responderGreaterThanInitiator: Boolean) {
		val lowUuid = "00000000-0000-0000-0000-000000000051"
		val bridgeUuid = "00000000-0000-0000-0000-000000000052"
		val highUuid = "00000000-0000-0000-0000-000000000053"

		val initiatorUuid = if (responderGreaterThanInitiator) lowUuid else highUuid
		val responderUuid = if (responderGreaterThanInitiator) highUuid else lowUuid

		val initiator = network.createNode("Init", initiatorUuid)
		val bridge = network.createNode("Bridge", bridgeUuid)
		val responder = network.createNode("Resp", responderUuid)

		runBlocking {
			network.markVerifiedPair(initiator, bridge)
			network.markVerifiedPair(bridge, responder)
			network.markVerifiedPair(initiator, responder, trustStatus = "VerifiedMutual")
		}
		network.connectAndAwait(initiator, bridge, expectAuthenticated = true)
		network.connectAndAwait(bridge, responder, expectAuthenticated = true)

		// Drop the first MultiHopKeyExchange(isReply = true) sent from Responder (at bridge -> initiator)
		val dropFirstReply = AtomicBoolean(true)
		network.packetInterceptor = { trace ->
			val isMhkexReplyFromResponder = trace.fromUuid == bridge.uuid &&
				trace.toUuid == initiator.uuid &&
				trace.innerType == PayloadType.MultiHopKeyExchange &&
				(trace.innerBody?.firstOrNull() == 1.toByte())
			if (isMhkexReplyFromResponder && dropFirstReply.compareAndSet(true, false)) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		// Initiator triggers MultiHopKeyExchange(isReply = false)
		initiator.service.sendEncryptedMessage(responder.uuid, "unsent-init")
		awaitUntil {
			responder.keyStore.getRatchetState(initiator.uuid) != null &&
				network.traces.any {
					it.fromUuid == bridge.uuid &&
						it.toUuid == initiator.uuid &&
						it.innerType == PayloadType.MultiHopKeyExchange &&
						it.innerBody?.firstOrNull() == 1.toByte()
				}
		}
		assertNull(initiator.keyStore.getRatchetState(responder.uuid))

		// Responder sends 1 encrypted message BEFORE Initiator retries (advances Responder sendCount to 1)
		responder.service.sendEncryptedMessage(initiator.uuid, "early-before-retry")
		awaitUntil {
			(responder.keyStore.getRatchetState(initiator.uuid)?.sendCount ?: 0) == 1 &&
				!network.hasInFlightDeliveries()
		}
		Thread.sleep(100)
		assertNull(initiator.keyStore.getRatchetState(responder.uuid))
		assertTrue(initiator.messageDao.allMessages().isEmpty())

		// Ensure timestamp advances (> prevTs) before Initiator retries MultiHopKeyExchange
		Thread.sleep(20)
		initiator.service.sendEncryptedMessage(responder.uuid, "unsent-retry")
		awaitUntil { initiator.keyStore.getRatchetState(responder.uuid) != null }
		assertNotNull(responder.keyStore.getRatchetState(initiator.uuid))

		// Verify bidirectional encrypted chat + ChatAck works after recovery
		Thread.sleep(550)
		initiator.service.sendEncryptedMessage(responder.uuid, "post-recovery-init-to-resp")
		awaitUntil { responder.messageDao.allMessages().any { it.content == "post-recovery-init-to-resp" } }
		awaitUntil {
			initiator.messageDao.allMessages().any {
				it.content == "post-recovery-init-to-resp" && it.status == "DELIVERED"
			}
		}

		responder.service.sendEncryptedMessage(initiator.uuid, "post-recovery-resp-to-init")
		awaitUntil { initiator.messageDao.allMessages().any { it.content == "post-recovery-resp-to-init" } }
		awaitUntil {
			responder.messageDao.allMessages().any {
				it.content == "post-recovery-resp-to-init" && it.status == "DELIVERED"
			}
		}
	}

	private fun buildSignedVerifyResponse(
		signer: MeshNode,
		verifier: MeshNode,
		nonce: ByteArray,
		rawNameBytes: ByteArray
	): ByteArray {
		val authToken = "auth-${minOf(signer.uuid, verifier.uuid)}-${maxOf(signer.uuid, verifier.uuid)}"
		@Suppress("DEPRECATION")
		val linkToken = ConnectionInfo(signer.uuid, authToken, false).rawAuthenticationToken
		val nameField = ByteBuffer.allocate(2 + rawNameBytes.size)
			.putShort(rawNameBytes.size.toShort())
			.put(rawNameBytes)
			.array()
		val sig = signer.keyStore.signData(
			"NODUS_AUTH_V1:${signer.uuid}:${verifier.uuid}:".toByteArray(Charsets.UTF_8) +
				linkToken + nonce + nameField
		)
		return ByteBuffer.allocate(1 + nameField.size + sig.size).apply {
			put(PayloadType.VerifyResponse.code)
			put(nameField)
			put(sig)
		}.array()
	}

	private fun buildSignedMultiHopKeyExchange(
		sender: MeshNode,
		targetUuid: String,
		isReply: Boolean,
		timestamp: Long,
		ephPubBytes: ByteArray,
		rawNameBytes: ByteArray
	): ByteArray {
		val replyByte: Byte = if (isReply) 1 else 0
		val ephAndName = ByteBuffer.allocate(2 + ephPubBytes.size + 2 + rawNameBytes.size).apply {
			putShort(ephPubBytes.size.toShort())
			put(ephPubBytes)
			putShort(rawNameBytes.size.toShort())
			put(rawNameBytes)
		}.array()
		val header = "NODUS_MHKEX_V1:${sender.uuid}:$targetUuid:$timestamp:".toByteArray(Charsets.UTF_8) +
			byteArrayOf(replyByte)
		val sig = sender.keyStore.signData(header + ephAndName)
		val senderBytes = sender.uuid.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		return ByteBuffer.allocate(
			1 + 1 + 8 + 2 + senderBytes.size + 2 + targetBytes.size + ephAndName.size + sig.size
		).apply {
			put(PayloadType.MultiHopKeyExchange.code)
			put(replyByte)
			putLong(timestamp)
			putShort(senderBytes.size.toShort())
			put(senderBytes)
			putShort(targetBytes.size.toShort())
			put(targetBytes)
			put(ephAndName)
			put(sig)
		}.array()
	}

	@Test
	fun verifiedOneHopReconnect_verifyResponseSyncsUpdatedDisplayNameWithoutBeacon() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000061")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000062")
		network.markVerifiedPair(a, b)

		b.service.currentSessionDisplayName = "Bob Renamed"
		network.connectAndAwait(a, b, expectAuthenticated = true)

		awaitUntil {
			runBlocking { a.nodeDao.getNodeById(b.uuid)?.displayName } == "Bob Renamed" &&
				PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }?.let {
					it.displayName == "Bob Renamed" && it.isVerified
				} == true &&
				!network.hasInFlightDeliveries()
		}
		assertTrue(network.traces.none { it.innerType == PayloadType.PresenceBeacon })
	}

	@Test
	fun verifyResponse_tamperedNameAndMalformedBounds_areRejectedAndPreserveStoredName() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000071")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000072")
		network.markVerifiedPair(a, b)
		b.service.currentSessionDisplayName = "Bob Fresh"

		// Hold valid VerifyResponse from B -> A, inject malformed packets first, then release valid one
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		network.connectAndAwait(a, b, expectAuthenticated = false)
		awaitUntil { network.heldPackets.size == 1 }
		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		assertFalse(a.service.isEndpointAuthenticated(epAB))

		val callbackOnA = a.transport.endpointPayloadCallbacks[epAB]!!
		val overLimit = ByteBuffer.allocate(1 + 2 + 257 + 4).apply {
			put(PayloadType.VerifyResponse.code)
			putShort(257.toShort())
			put(ByteArray(257) { 'x'.code.toByte() })
			putInt(0x12345678)
		}.array()
		val negativeLen = ByteBuffer.allocate(1 + 2 + 4).apply {
			put(PayloadType.VerifyResponse.code)
			putShort((-1).toShort())
			putInt(0x12345678)
		}.array()
		val truncated = byteArrayOf(PayloadType.VerifyResponse.code, 0x00, 0x10, 0x41, 0x42)

		callbackOnA.onPayloadReceived(epAB, Payload.fromBytes(overLimit))
		callbackOnA.onPayloadReceived(epAB, Payload.fromBytes(negativeLen))
		callbackOnA.onPayloadReceived(epAB, Payload.fromBytes(truncated))
		Thread.sleep(100)

		assertFalse(a.service.isEndpointAuthenticated(epAB))
		assertEquals("Bob", a.nodeDao.getNodeById(b.uuid)?.displayName)

		// Releasing valid held VerifyResponse now succeeds cleanly
		network.releaseHeldPacket(0)
		awaitUntil {
			a.service.isEndpointAuthenticated(epAB) &&
				b.service.isEndpointAuthenticated(b.service.connectedEndpointFor(a.uuid)!!) &&
				runBlocking { a.nodeDao.getNodeById(b.uuid)?.displayName } == "Bob Fresh"
		}

		// Now test tampered display name on reconnect -> signature fails and disconnects
		a.transport.disconnectFromEndpoint(epAB)
		awaitUntil { a.service.connectedEndpointFor(b.uuid) == null && !network.hasInFlightDeliveries() }
		a.nodeDao.updateDisplayName(b.uuid, "Bob")
		b.service.currentSessionDisplayName = "Bob Real"

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		network.connectAndAwait(a, b, expectAuthenticated = false)
		awaitUntil { network.heldPackets.size == 1 }
		val heldValid = network.heldPackets.removeAt(0)
		val tamperedBytes = heldValid.bytes.copyOf().apply {
			// byte[0]=type, [1..2]=nameLen, [3..10]="Bob Real"
			this[3] = 'M'.code.toByte()
		}
		heldValid.targetNode.transport.endpointPayloadCallbacks[heldValid.receiverEndpointId]!!
			.onPayloadReceived(heldValid.receiverEndpointId, Payload.fromBytes(tamperedBytes))
		awaitUntil { a.service.connectedEndpointFor(b.uuid) == null && !network.hasInFlightDeliveries() }
		assertEquals("Bob", a.nodeDao.getNodeById(b.uuid)?.displayName)
	}

	@Test
	fun verifyResponse_emptySanitizedNameAndMax256Bytes_preserveOrSyncAsSpecified() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000081")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000082")
		network.markVerifiedPair(a, b)

		fun reconnectWithSignedVerifyResponse(rawNameBytes: ByteArray) {
			val capturedNonce = AtomicReference<ByteArray?>(null)
			network.packetInterceptor = { trace ->
				when {
					trace.fromUuid == a.uuid && trace.toUuid == b.uuid && trace.outerType == PayloadType.VerifyChallenge -> {
						capturedNonce.set(trace.bytes.copyOfRange(1, trace.bytes.size))
						InterceptAction.Deliver
					}
					trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse -> {
						InterceptAction.Tamper(
							buildSignedVerifyResponse(b, a, capturedNonce.get()!!, rawNameBytes)
						)
					}
					else -> InterceptAction.Deliver
				}
			}
			network.connectAndAwait(a, b, expectAuthenticated = true)
		}

		// Empty/whitespace after sanitization -> auth succeeds, stored name kept
		reconnectWithSignedVerifyResponse(" \n\t ".toByteArray(Charsets.UTF_8))
		awaitUntil {
			PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }?.isVerified == true &&
				!network.hasInFlightDeliveries()
		}
		assertEquals("Bob", a.nodeDao.getNodeById(b.uuid)?.displayName)
		assertEquals("Bob", PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }?.displayName)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		a.transport.disconnectFromEndpoint(epAB)
		awaitUntil { a.service.connectedEndpointFor(b.uuid) == null && !network.hasInFlightDeliveries() }

		// Exact 256-byte UTF-8 boundary -> accepted by parser, sanitized/truncated to 64 chars
		reconnectWithSignedVerifyResponse("z".repeat(256).toByteArray(Charsets.UTF_8))
		awaitUntil {
			runBlocking { a.nodeDao.getNodeById(b.uuid)?.displayName } == "z".repeat(64) &&
				PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }?.let {
					it.displayName == "z".repeat(64) && it.isVerified
				} == true
		}
	}

	@Test
	fun twoHopMutualVerification_syncsDisplayNamesImmediatelyForBothUuidOrderings() {
		runTwoHopNameSyncScenario(initiatorSmallerThanTarget = true)
		network.shutDown()
		PeerRepository.clearAll()
		network = FakeMeshNetwork()
		runTwoHopNameSyncScenario(initiatorSmallerThanTarget = false)
	}

	private fun runTwoHopNameSyncScenario(initiatorSmallerThanTarget: Boolean) = runBlocking {
		val lowUuid = "00000000-0000-0000-0000-000000000091"
		val bridgeUuid = "00000000-0000-0000-0000-000000000092"
		val highUuid = "00000000-0000-0000-0000-000000000093"

		val initUuid = if (initiatorSmallerThanTarget) lowUuid else highUuid
		val targetUuid = if (initiatorSmallerThanTarget) highUuid else lowUuid

		val initiator = network.createNode("Init", initUuid)
		val bridge = network.createNode("Bridge", bridgeUuid)
		val target = network.createNode("Target", targetUuid)

		network.markVerifiedPair(initiator, bridge)
		network.markVerifiedPair(bridge, target)
		network.connectAndAwait(initiator, bridge, expectAuthenticated = true)
		network.connectAndAwait(bridge, target, expectAuthenticated = true)

		// Simulate fresh-install names & missing/placeholder peer entries prior to mutual verification
		initiator.service.currentSessionDisplayName = "Alice Fresh"
		target.service.currentSessionDisplayName = "Charlie Fresh"
		PeerRepository.updatePeerDisplayName(initiator.uuid, "Node-${initiator.uuid.take(5)}")
		PeerRepository.updatePeerDisplayName(target.uuid, "Node-${target.uuid.take(5)}")

		initiator.service.verifyPeer(target.uuid)

		awaitUntil(timeoutMs = 8000L) {
			initiator.keyStore.getRatchetState(target.uuid) != null &&
				target.keyStore.getRatchetState(initiator.uuid) != null
		}

		assertTrue(network.traces.none { it.innerType == PayloadType.PresenceBeacon })
		assertEquals("Charlie Fresh", initiator.nodeDao.getNodeById(target.uuid)?.displayName)
		assertEquals("Alice Fresh", target.nodeDao.getNodeById(initiator.uuid)?.displayName)
		assertEquals(
			"Charlie Fresh",
			PeerRepository.peers.value.firstOrNull { it.uuid == target.uuid }?.displayName
		)
		assertEquals(
			"Alice Fresh",
			PeerRepository.peers.value.firstOrNull { it.uuid == initiator.uuid }?.displayName
		)
	}

	@Test
	fun multiHopKeyExchange_tamperedOrMalformedBounds_areRejectedAndBlankSanitizedNamePreserved() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000a1")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-0000000000a2")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-0000000000a3")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		network.markVerifiedPair(a, c, trustStatus = "VerifiedMutual")
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		val ephC = CryptoManager.generateEcKeyPair()
		val ephPub = ephC.public.encoded
		val senderBytes = c.uuid.toByteArray(Charsets.UTF_8)
		val targetBytes = a.uuid.toByteArray(Charsets.UTF_8)

		// 1. Malformed bounds (>256, negative, truncated) must be rejected before allocating
		val invalidNameSpecs = listOf(
			257 to (ByteArray(257) { 'y'.code.toByte() } + ByteArray(4)),
			-1 to ByteArray(4),
			16 to byteArrayOf(0x41, 0x42)
		)
		invalidNameSpecs.forEachIndexed { idx, (declaredLen, trailing) ->
			val malformed = ByteBuffer.allocate(
				1 + 1 + 8 + 2 + senderBytes.size + 2 + targetBytes.size + 2 + ephPub.size + 2 + trailing.size
			).apply {
				put(PayloadType.MultiHopKeyExchange.code)
				put(0)
				putLong(System.currentTimeMillis() + idx)
				putShort(senderBytes.size.toShort())
				put(senderBytes)
				putShort(targetBytes.size.toShort())
				put(targetBytes)
				putShort(ephPub.size.toShort())
				put(ephPub)
				putShort(declaredLen.toShort())
				put(trailing)
			}.array()
			network.injectRawEnvelope(b, a, buildFloodEnvelope(SecureRandom().nextLong(), 3, malformed))
		}
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertNull(a.keyStore.getRatchetState(c.uuid))
		assertEquals("Charlie", a.nodeDao.getNodeById(c.uuid)?.displayName)

		// 2. Tampered display name in both isReply=false and isReply=true fails ECDSA verification
		val nameOffset = 1 + 1 + 8 + 2 + senderBytes.size + 2 + targetBytes.size + 2 + ephPub.size + 2
		for (isReply in listOf(false, true)) {
			val validSigned = buildSignedMultiHopKeyExchange(
				sender = c,
				targetUuid = a.uuid,
				isReply = isReply,
				timestamp = System.currentTimeMillis() + 10 + if (isReply) 1 else 0,
				ephPubBytes = ephPub,
				rawNameBytes = "Charlie Spoof".toByteArray(Charsets.UTF_8)
			)
			val tamperedSigned = validSigned.copyOf().apply {
				this[nameOffset] = 'X'.code.toByte()
			}
			network.injectRawEnvelope(b, a, buildFloodEnvelope(SecureRandom().nextLong(), 3, tamperedSigned))
		}
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertNull(a.keyStore.getRatchetState(c.uuid))
		assertEquals("Charlie", a.nodeDao.getNodeById(c.uuid)?.displayName)

		// 3. Valid signed MultiHopKeyExchange with empty/control-only name preserves stored name while completing KEX
		val blankSigned = buildSignedMultiHopKeyExchange(
			sender = c,
			targetUuid = a.uuid,
			isReply = false,
			timestamp = System.currentTimeMillis() + 20,
			ephPubBytes = ephPub,
			rawNameBytes = " \u202E\n ".toByteArray(Charsets.UTF_8)
		)
		network.injectRawEnvelope(b, a, buildFloodEnvelope(SecureRandom().nextLong(), 3, blankSigned))
		awaitUntil { a.keyStore.getRatchetState(c.uuid) != null }
		assertEquals("Charlie", a.nodeDao.getNodeById(c.uuid)?.displayName)
		assertEquals("Charlie", PeerRepository.peers.value.firstOrNull { it.uuid == c.uuid }?.displayName)
	}

	private fun buildSignedKeyExchange(
		sender: MeshNode,
		targetUuid: String,
		isReply: Boolean,
		ephPubBytes: ByteArray
	): ByteArray {
		val replyByte: Byte = if (isReply) 1 else 0
		val idPub = sender.keyStore.getMyIdentityPublicKeyBytes()
		val signedData = "NODUS_KEX_V1:${sender.uuid}:$targetUuid:".toByteArray(Charsets.UTF_8) +
			byteArrayOf(replyByte) + ephPubBytes
		val sig = sender.keyStore.signData(signedData)
		return ByteBuffer.allocate(1 + 1 + 2 + ephPubBytes.size + 2 + idPub.size + 2 + sig.size).apply {
			put(PayloadType.KeyExchange.code)
			put(replyByte)
			putShort(ephPubBytes.size.toShort())
			put(ephPubBytes)
			putShort(idPub.size.toShort())
			put(idPub)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
	}

	@Test
	fun backToBackVerificationRequests_singleFlightGuardRejectsSecondPeerWithoutOrphanedKeyPairs() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000b1")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-0000000000b2")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-0000000000b3")
		val bridge = network.createNode("Bridge", "00000000-0000-0000-0000-0000000000b4")

		network.markVerifiedPair(a, bridge)
		network.connectAndAwait(a, bridge, expectAuthenticated = true)
		network.connectAndAwait(a, b, expectAuthenticated = false)
		network.connectAndAwait(a, c, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epAC = a.service.connectedEndpointFor(c.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		a.service.kexReplyTimeoutMs = 150L

		// 1. Back-to-back startKeyExchange() on two unverified peers: only first proceeds; timeout clears keypair cleanly
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.KeyExchange) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		a.service.startKeyExchange(epAC)

		awaitUntil {
			network.traces.any { it.fromUuid == a.uuid && it.toUuid == b.uuid && it.outerType == PayloadType.KeyExchange }
		}
		awaitUntil(timeoutMs = 1500L) {
			a.service.activeLocalKeyPairCount() == 0 && !network.hasInFlightDeliveries()
		}
		Thread.sleep(100)

		assertTrue(network.traces.none { it.toUuid == c.uuid && it.outerType == PayloadType.KeyExchange })
		assertEquals(0, a.service.activeLocalKeyPairCount())

		// Clear B's dialog and verify back-to-back verifyPeer() also admits only the first peer
		b.service.rejectSasVerification(a.uuid, epBA)
		assertNull(PeerRepository.activeSasVerification.value)
		network.traces.clear()
		network.packetInterceptor = { InterceptAction.Deliver }

		a.service.verifyPeer(b.uuid)
		a.service.verifyPeer(c.uuid)
		a.service.startKeyExchange(epAC)

		awaitUntil {
			network.traces.any {
				it.fromUuid == a.uuid && it.toUuid == bridge.uuid && it.innerType == PayloadType.MutualVerifyRequest
			} && !network.hasInFlightDeliveries()
		}
		Thread.sleep(100)

		val mvrTraces = network.traces.filter {
			it.fromUuid == a.uuid && it.toUuid == bridge.uuid && it.innerType == PayloadType.MutualVerifyRequest
		}
		assertEquals(1, mvrTraces.size)
		val bodyText = String(mvrTraces.single().innerBody!!, Charsets.UTF_8)
		assertTrue(bodyText.contains(b.uuid))
		assertFalse(bodyText.contains(c.uuid))
		assertTrue(network.traces.none { it.toUuid == c.uuid && it.outerType == PayloadType.KeyExchange })
		assertEquals(0, a.service.activeLocalKeyPairCount())
	}

	@Test
	fun droppedKeyExchangeReply_clearsStateAfterTimeoutAndRetryOpensSas() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000c1")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-0000000000c2")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		a.service.kexReplyTimeoutMs = 150L

		// First attempt: drop B's KeyExchange(isReply = true)
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid &&
				trace.toUuid == a.uuid &&
				trace.outerType == PayloadType.KeyExchange &&
				trace.bytes.getOrNull(1) == 1.toByte()
			) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		awaitUntil {
			network.traces.any {
				it.fromUuid == b.uuid && it.toUuid == a.uuid && it.outerType == PayloadType.KeyExchange
			}
		}
		awaitUntil(timeoutMs = 1500L) { a.service.activeLocalKeyPairCount() == 0 }
		assertNull(PeerRepository.activeSasVerification.value?.takeIf { it.endpointId == epAB })

		// Reset B's shared-JVM dialog state so retry tests A's own SAS dialog cleanly
		b.service.rejectSasVerification(a.uuid, epBA)
		assertNull(PeerRepository.activeSasVerification.value)
		a.service.kexReplyTimeoutMs = 1_000L

		// Retry: drop A's KeyExchange(isReply = false) to B (isolating B from shared PeerRepository) and deliver signed reply from B
		val ephB = CryptoManager.generateEcKeyPair()
		network.traces.clear()
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == a.uuid &&
				trace.toUuid == b.uuid &&
				trace.outerType == PayloadType.KeyExchange &&
				trace.bytes.getOrNull(1) == 0.toByte()
			) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		awaitUntil {
			network.traces.any {
				it.fromUuid == a.uuid &&
					it.toUuid == b.uuid &&
					it.outerType == PayloadType.KeyExchange &&
					it.bytes.getOrNull(1) == 0.toByte()
			} && a.service.activeLocalKeyPairCount() == 1
		}
		val replyPacket = buildSignedKeyExchange(b, a.uuid, isReply = true, ephPubBytes = ephB.public.encoded)
		a.transport.endpointPayloadCallbacks[epAB]?.onPayloadReceived(epAB, Payload.fromBytes(replyPacket))
		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == b.uuid && it.endpointId == epAB
			} == true
		}
		assertEquals(0, a.service.activeLocalKeyPairCount())
	}

	@Test
	fun abandonedSasDialog_autoClearsAfterTimeoutAndAllowsSubsequentKeyExchange() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000d1")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-0000000000d2")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		b.service.sasDialogTimeoutMs = 200L

		val ephA1 = CryptoManager.generateEcKeyPair()
		val kex1 = buildSignedKeyExchange(a, b.uuid, isReply = false, ephPubBytes = ephA1.public.encoded)
		b.transport.endpointPayloadCallbacks[epBA]!!.onPayloadReceived(epBA, Payload.fromBytes(kex1))

		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == a.uuid && it.endpointId == epBA
			} == true
		}

		// Never tap confirm/cancel -> sasDialogTimeoutMs auto-clears the dialog
		awaitUntil(timeoutMs = 1500L) { PeerRepository.activeSasVerification.value == null }
		assertEquals(0, b.service.activeLocalKeyPairCount())

		// Wait past the 2s unsolicited KeyExchange rate-limit window, then resend KeyExchange cleanly
		Thread.sleep(2050)
		val ephA2 = CryptoManager.generateEcKeyPair()
		val kex2 = buildSignedKeyExchange(a, b.uuid, isReply = false, ephPubBytes = ephA2.public.encoded)
		b.transport.endpointPayloadCallbacks[epBA]!!.onPayloadReceived(epBA, Payload.fromBytes(kex2))

		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == a.uuid && it.endpointId == epBA
			} == true
		}
		assertEquals(0, b.service.activeLocalKeyPairCount())
	}

	@Test
	fun keyExchangeReply_droppedWhileDialogActiveOrAlreadyVerified_clearsLocalKeyPairs() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000e1")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-0000000000e2")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!

		// 1. Reply dropped because activeSasVerification != null must still clear localKeyPairs[epAB] immediately
		a.service.startKeyExchange(epAB)
		awaitUntil {
			network.traces.any {
				it.fromUuid == b.uuid && it.toUuid == a.uuid && it.outerType == PayloadType.KeyExchange
			} && !network.hasInFlightDeliveries()
		}
		awaitUntil { a.service.activeLocalKeyPairCount() == 0 }

		// 2. Reply dropped because peer became verified must also clear localKeyPairs[epAB] immediately
		b.service.rejectSasVerification(a.uuid, epBA)
		assertNull(PeerRepository.activeSasVerification.value)

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == a.uuid && trace.toUuid == b.uuid && trace.outerType == PayloadType.KeyExchange) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}
		a.service.startKeyExchange(epAB)
		awaitUntil { network.heldPackets.size == 1 && a.service.activeLocalKeyPairCount() == 1 }

		network.markVerifiedPair(a, b)
		val ephB = CryptoManager.generateEcKeyPair()
		val lateReply = buildSignedKeyExchange(b, a.uuid, isReply = true, ephPubBytes = ephB.public.encoded)
		a.transport.endpointPayloadCallbacks[epAB]!!.onPayloadReceived(epAB, Payload.fromBytes(lateReply))

		awaitUntil { a.service.activeLocalKeyPairCount() == 0 }
	}

	@Test
	fun updateSessionDisplayName_propagatesImmediatelyToAlreadyConnected1HopVerifiedPeerAndDedups() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-0000000000f1")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-0000000000f2")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		assertEquals("Alice", b.nodeDao.getNodeById(a.uuid)?.displayName)
		network.traces.clear()

		// Simulate Login / AppNavigation committing a new name after MeshService already connected
		a.service.updateSessionDisplayName("Alice Renamed")
		// Redundant duplicate call with the same sanitized name must not emit a second beacon
		a.service.updateSessionDisplayName("  Alice Renamed\n ")

		awaitUntil {
			runBlocking { b.nodeDao.getNodeById(a.uuid)?.displayName } == "Alice Renamed" &&
				PeerRepository.peers.value.firstOrNull { it.uuid == a.uuid }?.displayName == "Alice Renamed"
		}
		Thread.sleep(100)
		awaitUntil { !network.hasInFlightDeliveries() }

		val beaconTraces = network.traces.filter {
			it.fromUuid == a.uuid && it.toUuid == b.uuid && it.innerType == PayloadType.PresenceBeacon
		}
		assertEquals(1, beaconTraces.size)
		val peerOnB = PeerRepository.peers.value.firstOrNull { it.uuid == a.uuid }
		assertEquals(true, peerOnB?.isVerified)
		assertEquals(1, peerOnB?.hops)

		// Direct disconnect + endpoint loss must still remove peer cleanly (no stale peerLastSeen entry created by 1-hop beacon)
		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		a.transport.disconnectFromEndpoint(a.service.connectedEndpointFor(b.uuid)!!)
		b.transport.discoveryCallback?.onEndpointLost(epBA)
		awaitUntil { PeerRepository.peers.value.none { it.uuid == a.uuid } }
	}

	@Test
	fun updateSessionDisplayName_propagatesAcrossHopsToAlreadyConnected2HopVerifiedPeer() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000101")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000102")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000103")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(b, c)
		network.markVerifiedPair(a, c, trustStatus = "VerifiedMutual")
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(b, c, expectAuthenticated = true)

		assertEquals("Alice", b.nodeDao.getNodeById(a.uuid)?.displayName)
		assertEquals("Alice", c.nodeDao.getNodeById(a.uuid)?.displayName)

		a.service.updateSessionDisplayName("Alice 2Hop")

		awaitUntil {
			runBlocking {
				b.nodeDao.getNodeById(a.uuid)?.displayName == "Alice 2Hop" &&
					c.nodeDao.getNodeById(a.uuid)?.displayName == "Alice 2Hop"
			} && PeerRepository.peers.value.firstOrNull { it.uuid == a.uuid }?.displayName == "Alice 2Hop"
		}
	}

	@Test
	fun presenceBeacon_onConnectedVerifiedNeighbor_enforcesSignatureTimestampAndRateLimit() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000111")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000112")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		val ts1 = System.currentTimeMillis() + 100
		fun buildCustomBeacon(name: String, ts: Long, signer: MeshNode = a): ByteArray {
			val uuidBytes = a.uuid.toByteArray(Charsets.UTF_8)
			val nameBytes = name.toByteArray(Charsets.UTF_8)
			val sig = signer.keyStore.signData("${a.uuid}:$name:$ts".toByteArray(Charsets.UTF_8))
			return ByteBuffer.allocate(1 + 8 + 2 + uuidBytes.size + 2 + nameBytes.size + 2 + sig.size).apply {
				put(PayloadType.PresenceBeacon.code)
				putLong(ts)
				putShort(uuidBytes.size.toShort())
				put(uuidBytes)
				putShort(nameBytes.size.toShort())
				put(nameBytes)
				putShort(sig.size.toShort())
				put(sig)
			}.array()
		}

		// 1. Valid signed beacon updates connected 1-hop verified neighbor
		network.injectRawEnvelope(a, b, buildFloodEnvelope(SecureRandom().nextLong(), 4, buildCustomBeacon("Alice V1", ts1)))
		awaitUntil { runBlocking { b.nodeDao.getNodeById(a.uuid)?.displayName } == "Alice V1" }

		// 2. Burst within RATE_LIMIT_MS (500ms) is dropped by handleFloodEnvelope
		network.injectRawEnvelope(
			a,
			b,
			buildFloodEnvelope(SecureRandom().nextLong(), 4, buildCustomBeacon("Alice Burst", ts1 + 10))
		)
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }
		assertEquals("Alice V1", b.nodeDao.getNodeById(a.uuid)?.displayName)

		// 3. After rate-limit window, stale timestamp (<= ts1) and invalid signature (wrong signer) are both rejected
		Thread.sleep(550)
		network.injectRawEnvelope(
			a,
			b,
			buildFloodEnvelope(SecureRandom().nextLong(), 4, buildCustomBeacon("Alice Stale", ts1))
		)
		Thread.sleep(550)
		network.injectRawEnvelope(
			a,
			b,
			buildFloodEnvelope(SecureRandom().nextLong(), 4, buildCustomBeacon("Alice Forged", ts1 + 20, signer = b))
		)
		Thread.sleep(150)
		awaitUntil { !network.hasInFlightDeliveries() }
		assertEquals("Alice V1", b.nodeDao.getNodeById(a.uuid)?.displayName)

		// 4. Subsequent valid newer signed beacon updates cleanly
		Thread.sleep(550)
		network.injectRawEnvelope(
			a,
			b,
			buildFloodEnvelope(SecureRandom().nextLong(), 4, buildCustomBeacon("Alice V2", ts1 + 30))
		)
		awaitUntil {
			runBlocking { b.nodeDao.getNodeById(a.uuid)?.displayName } == "Alice V2" &&
				PeerRepository.peers.value.firstOrNull { it.uuid == a.uuid }?.displayName == "Alice V2"
		}
	}

	@Test
	fun chatBoundaries_blankAndOver256RejectedOnSend_oversizedDecryptedDroppedOnReceive() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000501")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000502")
		network.markVerifiedPair(a, b)
		seedRatchetPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		val sendResults = mutableListOf<String?>()
		a.service.sendEncryptedMessage(b.uuid, "") { sendResults.add(it) }
		a.service.sendEncryptedMessage(b.uuid, "   \n\t  ") { sendResults.add(it) }
		a.service.sendEncryptedMessage(b.uuid, "a".repeat(257)) { sendResults.add(it) }

		assertEquals(listOf<String?>(null, null, null), sendResults)
		assertTrue(a.messageDao.allMessages().isEmpty())
		assertTrue(network.traces.none { it.innerType == PayloadType.ChatMessage })
		assertEquals(0, a.keyStore.getRatchetState(b.uuid)?.sendCount)

		// Exact 256-char trimmed message succeeds (also initializes A's sendChainKey for the next check)
		val exact256Result = AtomicReference<String?>()
		a.service.sendEncryptedMessage(b.uuid, "  " + "m".repeat(256) + "  ") { exact256Result.set(it) }
		awaitUntil {
			exact256Result.get() != null &&
				b.messageDao.allMessages().any { it.content == "m".repeat(256) }
		}

		// Forge a valid ratchet-encrypted packet whose plaintext is 257 chars (bypassing sender take(256))
		val stateA = a.keyStore.getRatchetState(b.uuid)!!
		val mac = Mac.getInstance("HmacSHA256").apply {
			init(SecretKeySpec(stateA.sendChainKey!!, "HmacSHA256"))
		}
		val msgKey = mac.doFinal(byteArrayOf(0x02))
		val headerBytes = ByteBuffer.allocate(2 + stateA.dhsPublic.size + 4 + 4).apply {
			putShort(stateA.dhsPublic.size.toShort())
			put(stateA.dhsPublic)
			putInt(stateA.prevChainLen)
			putInt(stateA.sendCount)
		}.array()
		val oversizedMsgId = UUID.randomUUID()
		val aad = "$oversizedMsgId:${a.uuid}:${b.uuid}".toByteArray(Charsets.UTF_8)
		val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
			init(Cipher.ENCRYPT_MODE, SecretKeySpec(msgKey, "AES"))
			updateAAD(headerBytes + aad)
		}
		val ratchetPacket = headerBytes + cipher.iv + cipher.doFinal("z".repeat(257).toByteArray(Charsets.UTF_8))
		val oversizedChatBody = TestPacketBuilders.buildChatMessagePacket(oversizedMsgId, a.uuid, b.uuid, ratchetPacket)

		val recvCountBefore = b.keyStore.getRatchetState(a.uuid)!!.recvCount
		Thread.sleep(550)
		network.traces.clear()
		network.injectRawEnvelope(a, b, buildFloodEnvelope(SecureRandom().nextLong(), 4, oversizedChatBody))
		awaitUntil { !network.hasInFlightDeliveries() }
		Thread.sleep(150)

		assertEquals(1, b.messageDao.allMessages().size)
		assertEquals(recvCountBefore, b.keyStore.getRatchetState(a.uuid)?.recvCount)
		assertTrue(network.traces.none { it.innerType == PayloadType.ChatAck })
	}

	@Test
	fun chatAck_tamperedSignatureOrWrongSender_leavesStatusAsSent() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000511")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000512")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000513")

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(a, c)
		seedRatchetPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(a, c, expectAuthenticated = true)

		// Drop legitimate ACK from B -> A so message stays SENT on A
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.innerType == PayloadType.ChatAck) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		val msgIdRef = AtomicReference<String?>(null)
		a.service.sendEncryptedMessage(b.uuid, "check-ack-auth") { msgIdRef.set(it) }
		awaitUntil {
			msgIdRef.get() != null &&
				b.messageDao.allMessages().any { it.content == "check-ack-auth" } &&
				!network.hasInFlightDeliveries()
		}
		val msgUuid = UUID.fromString(msgIdRef.get()!!)
		assertEquals("SENT", a.messageDao.allMessages().single { it.messageId == msgUuid.toString() }.status)

		val rng = SecureRandom()
		val validAckFromB = TestPacketBuilders.buildSignedChatAck(msgUuid, b.uuid, a.uuid, b.keyStore)
		val tamperedSigAck = validAckFromB.copyOf().apply {
			this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
		}
		val wrongKeyForB = TestPacketBuilders.buildSignedChatAck(msgUuid, b.uuid, a.uuid, c.keyStore)
		val wrongSenderValidSig = TestPacketBuilders.buildSignedChatAck(msgUuid, c.uuid, a.uuid, c.keyStore)

		network.injectRawEnvelope(b, a, buildFloodEnvelope(rng.nextLong(), 4, tamperedSigAck))
		network.injectRawEnvelope(b, a, buildFloodEnvelope(rng.nextLong(), 4, wrongKeyForB))
		network.injectRawEnvelope(c, a, buildFloodEnvelope(rng.nextLong(), 4, wrongSenderValidSig))
		Thread.sleep(100)
		awaitUntil { !network.hasInFlightDeliveries() }

		assertEquals("SENT", a.messageDao.allMessages().single { it.messageId == msgUuid.toString() }.status)

		// Genuine ChatAck from B updates status to DELIVERED
		network.packetInterceptor = { InterceptAction.Deliver }
		network.injectRawEnvelope(b, a, buildFloodEnvelope(rng.nextLong(), 4, validAckFromB))
		awaitUntil {
			a.messageDao.allMessages().single { it.messageId == msgUuid.toString() }.status == "DELIVERED"
		}
	}

	@Test
	fun largerUuidPeer_reconnectsViaFallbackAfterQuitWithoutSmallerUuidRediscovery_andSyncsName() = runBlocking {
		// A has smaller UUID, B has larger UUID
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000521")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000522")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!

		// Simulate disconnect + endpoint loss on A so A does NOT rediscover B
		a.transport.disconnectFromEndpoint(epAB)
		a.transport.discoveryCallback?.onEndpointLost(epAB)
		awaitUntil {
			a.service.connectedEndpointFor(b.uuid) == null &&
				b.service.connectedEndpointFor(a.uuid) == null &&
				a.service.discoveredEndpointCount() == 0
		}

		// B quits via ACTION_STOP_SERVICE, updates name, and restarts quickly in the same process
		val app = RuntimeEnvironment.getApplication()
		val stopIntent = Intent(app, MeshService::class.java).apply {
			action = "ACTION_STOP_SERVICE"
		}
		b.service.onStartCommand(stopIntent, 0, 1)
		shadowOf(Looper.getMainLooper()).idle()
		assertTrue(MeshService.isQuitting)
		assertNull(b.service.connectedEndpointFor(a.uuid))
		assertFalse(b.service.isEndpointAuthenticated(epBA))
		assertEquals(0, b.service.discoveredEndpointCount())

		b.service.reconnectFallbackDelayMs = 100L
		b.service.currentSessionDisplayName = "Bob Relaunched"
		b.service.onStartCommand(Intent(app, MeshService::class.java), 0, 2)
		assertFalse(MeshService.isQuitting)

		// Only B receives onEndpointFound for A; A never rediscovers B
		network.simulateSingleDiscovery(discoverer = b, target = a)
		assertEquals(0, a.service.discoveredEndpointCount())

		// Wait past B's 100ms fallback for B to initiate, authenticate, and push updated name in VerifyResponse
		awaitUntil(timeoutMs = 3000L) {
			a.service.isEndpointAuthenticated("ep-Alice-to-Bob") &&
				b.service.isEndpointAuthenticated("ep-Bob-to-Alice") &&
				runBlocking { a.nodeDao.getNodeById(b.uuid)?.displayName } == "Bob Relaunched"
		}
		assertEquals(0, a.service.discoveredEndpointCount())
		assertEquals(
			"Bob Relaunched",
			PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }?.displayName
		)
	}

	@Test
	fun transientConnectionFailure_retriesOnBeaconTickAndAuthenticatesCleanly() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000531")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000532")
		network.markVerifiedPair(a, b)

		b.service.reconnectFallbackDelayMs = 60_000L
		a.service.beaconIntervalMs = 80L
		a.service.restartPresenceBeaconLoopForTest()

		// Fail A's initial immediate requestConnection; A's beacon loop tick must retry and connect
		a.transport.nextRequestConnectionFailure = RuntimeException("transient Nearby failure")
		network.simulateSingleDiscovery(discoverer = a, target = b)
		shadowOf(Looper.getMainLooper()).idle()

		assertEquals(0, a.service.pendingConnectionCount())
		assertNull(a.service.connectedEndpointFor(b.uuid))

		awaitUntil(timeoutMs = 3000L) {
			shadowOf(Looper.getMainLooper()).idle()
			a.service.isEndpointAuthenticated("ep-Alice-to-Bob") &&
				b.service.isEndpointAuthenticated("ep-Bob-to-Alice")
		}
		assertEquals(0, a.service.pendingConnectionCount())
	}

	@Test
	fun quitAction_clearsAllConnectionAndDiscoveryMaps_andSameInstanceRelaunchReconnects() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000541")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000542")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000543")

		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		network.connectAndAwait(a, c, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epAC = a.service.connectedEndpointFor(c.uuid)!!

		// Populate active SAS state on A before Quit App
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == c.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.KeyExchange) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}
		a.service.startKeyExchange(epAC)
		awaitUntil { network.heldPackets.size == 1 && PeerRepository.activeSasVerification.value != null }
		PeerRepository.clearSasVerification()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)
		awaitUntil { PeerRepository.activeSasVerification.value?.peerUuid == c.uuid }

		assertNotNull(a.service.connectedEndpointFor(b.uuid))
		assertTrue(a.service.isEndpointAuthenticated(epAB))
		assertTrue(a.service.discoveredEndpointCount() > 0)
		assertTrue(a.service.authenticatedEndpointCount() > 0)
		assertTrue(a.service.hasActiveSessionKey(c.uuid))

		val app = RuntimeEnvironment.getApplication()
		val stopIntent = Intent(app, MeshService::class.java).apply {
			action = "ACTION_STOP_SERVICE"
		}
		a.service.onStartCommand(stopIntent, 0, 1)
		shadowOf(Looper.getMainLooper()).idle()

		assertTrue(MeshService.isQuitting)
		assertNull(a.service.connectedEndpointFor(b.uuid))
		assertNull(a.service.connectedEndpointFor(c.uuid))
		assertFalse(a.service.isEndpointAuthenticated(epAB))
		assertEquals(0, a.service.discoveredEndpointCount())
		assertEquals(0, a.service.initiatingEndpointCount())
		assertEquals(0, a.service.authenticatedEndpointCount())
		assertEquals(0, a.service.pendingConnectionCount())
		assertEquals(0, a.service.activeLocalKeyPairCount())
		assertFalse(a.service.hasActiveSessionKey(c.uuid))
		assertFalse(a.service.hasPendingPeerIdentity(c.uuid))
		assertNull(PeerRepository.activeSasVerification.value)
		assertTrue(PeerRepository.peers.value.isEmpty())

		// Clean B's side of the old link, then relaunch the exact same service instance A
		b.transport.disconnectFromEndpoint("ep-Bob-to-Alice")
		awaitUntil { b.service.connectedEndpointFor(a.uuid) == null && !network.hasInFlightDeliveries() }

		a.service.onStartCommand(Intent(app, MeshService::class.java), 0, 2)
		assertFalse(MeshService.isQuitting)

		network.connectAndAwait(a, b, expectAuthenticated = true)
		assertTrue(a.service.isEndpointAuthenticated("ep-Alice-to-Bob"))
		assertTrue(b.service.isEndpointAuthenticated("ep-Bob-to-Alice"))
	}

	@Test
	fun disconnectWithoutOnEndpointLost_evictsDiscoveredEndpointAndStopsRetries() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000551")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000552")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)

		assertEquals(1, a.service.discoveredEndpointCount())
		assertTrue(PeerRepository.peers.value.any { it.uuid == b.uuid })

		a.service.beaconIntervalMs = 60L
		a.service.restartPresenceBeaconLoopForTest()

		// Simulate disconnect on Nearby without invoking onEndpointLost on either peer
		b.transport.disconnectFromEndpoint("ep-Bob-to-Alice")
		awaitUntil {
			a.service.connectedEndpointFor(b.uuid) == null &&
				b.service.connectedEndpointFor(a.uuid) == null &&
				!network.hasInFlightDeliveries()
		}

		assertEquals(0, a.service.discoveredEndpointCount())
		assertTrue(PeerRepository.peers.value.none { it.uuid == b.uuid })

		// Subsequent beacon ticks must not attempt requestConnection for the dead endpoint
		a.transport.requestedEndpoints.clear()
		Thread.sleep(180)
		shadowOf(Looper.getMainLooper()).idle()
		assertTrue(a.transport.requestedEndpoints.isEmpty())
	}

	@Test
	fun endpointUnknownFailure_evictsImmediatelyWithZeroRetries() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000561")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000562")
		network.markVerifiedPair(a, b)

		b.service.reconnectFallbackDelayMs = 60_000L
		a.service.beaconIntervalMs = 60L
		a.service.restartPresenceBeaconLoopForTest()

		a.transport.nextRequestConnectionFailure =
			ApiException(Status(ConnectionsStatusCodes.STATUS_ENDPOINT_UNKNOWN))
		network.simulateSingleDiscovery(discoverer = a, target = b)

		awaitUntil(timeoutMs = 2000L) {
			shadowOf(Looper.getMainLooper()).idle()
			a.service.discoveredEndpointCount() == 0 &&
				a.service.pendingConnectionCount() == 0 &&
				PeerRepository.peers.value.none { it.uuid == b.uuid }
		}

		// Wait across multiple beacon ticks to confirm zero retries and no delayed re-upsert
		Thread.sleep(180)
		shadowOf(Looper.getMainLooper()).idle()
		assertEquals(listOf("ep-Alice-to-Bob"), a.transport.requestedEndpoints.toList())
		assertEquals(0, a.service.discoveredEndpointCount())
		assertTrue(PeerRepository.peers.value.none { it.uuid == b.uuid })
	}

	@Test
	fun twoConsecutiveConnectionFailures_evictsDeadEndpointAndStopsRetries() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000571")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000572")
		network.markVerifiedPair(a, b)

		b.service.reconnectFallbackDelayMs = 60_000L
		a.service.mutualVerifyFallbackMs = 50L

		// 1st RADIO_ERROR (count = 1) must retain discovered endpoint for retry
		a.transport.nextRequestConnectionFailure =
			ApiException(Status(ConnectionsStatusCodes.STATUS_RADIO_ERROR))
		network.simulateSingleDiscovery(discoverer = a, target = b)
		awaitUntil(timeoutMs = 2000L) {
			shadowOf(Looper.getMainLooper()).idle()
			a.transport.requestedEndpoints.size == 1 && a.service.pendingConnectionCount() == 0
		}
		assertEquals(1, a.service.discoveredEndpointCount())

		// STATUS_ALREADY_CONNECTED_TO_ENDPOINT must not increment failure count or evict
		a.transport.nextRequestConnectionFailure =
			ApiException(Status(ConnectionsStatusCodes.STATUS_ALREADY_CONNECTED_TO_ENDPOINT))
		a.service.verifyPeer(b.uuid)
		awaitUntil(timeoutMs = 2000L) {
			shadowOf(Looper.getMainLooper()).idle()
			a.transport.requestedEndpoints.size == 2 && a.service.pendingConnectionCount() == 0
		}
		assertEquals(1, a.service.discoveredEndpointCount())

		// 2nd RADIO_ERROR on beacon tick (count = 2 == MAX_RECONNECT_FAILURES) must evict and stop retries
		a.transport.nextRequestConnectionFailure =
			ApiException(Status(ConnectionsStatusCodes.STATUS_RADIO_ERROR))
		a.service.beaconIntervalMs = 60L
		a.service.restartPresenceBeaconLoopForTest()

		awaitUntil(timeoutMs = 2000L) {
			shadowOf(Looper.getMainLooper()).idle()
			a.transport.requestedEndpoints.size == 3 &&
				a.service.discoveredEndpointCount() == 0 &&
				PeerRepository.peers.value.none { it.uuid == b.uuid }
		}

		Thread.sleep(180)
		shadowOf(Looper.getMainLooper()).idle()
		assertEquals(3, a.transport.requestedEndpoints.size)
		assertEquals(0, a.service.discoveredEndpointCount())
		assertTrue(PeerRepository.peers.value.none { it.uuid == b.uuid })
	}
}

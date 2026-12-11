package com.nkminion.nodus.service

import android.os.Looper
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
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshRoutingTest {

	private lateinit var network: FakeMeshNetwork

	@Before
	fun setUp() {
		Dispatchers.setMain(Dispatchers.Unconfined)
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
}

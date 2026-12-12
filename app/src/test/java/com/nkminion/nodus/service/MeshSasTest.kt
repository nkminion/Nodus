package com.nkminion.nodus.service

import android.os.Looper
import com.google.android.gms.nearby.connection.ConnectionInfo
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
import org.junit.Assert.assertArrayEquals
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
import java.util.concurrent.atomic.AtomicReference

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MeshSasTest {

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

	private fun runFullSasHandshake(a: MeshNode, b: MeshNode) {
		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid &&
				trace.toUuid == a.uuid &&
				trace.outerType == PayloadType.KeyExchange &&
				trace.bytes.getOrNull(1) == 1.toByte()
			) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		awaitUntil {
			network.heldPackets.size == 1 &&
				PeerRepository.activeSasVerification.value?.let {
					it.peerUuid == a.uuid && it.endpointId == epBA
				} == true
		}
		val sasOnB = PeerRepository.activeSasVerification.value!!.sasCode

		// Simulate independent UI process for A before delivering B's reply
		PeerRepository.clearSasVerification()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)

		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == b.uuid && it.endpointId == epAB
			} == true
		}
		val sasOnA = PeerRepository.activeSasVerification.value!!.sasCode
		assertEquals(sasOnB, sasOnA)
		assertTrue(Regex("^[0-9]{6}$").matches(sasOnA))

		b.service.confirmSasVerification(a.uuid, epBA)
		awaitUntil { a.service.hasPendingPeerIdentity(b.uuid) }
		assertNull(runBlocking { a.nodeDao.getNodeById(b.uuid) })
		assertNull(runBlocking { b.nodeDao.getNodeById(a.uuid) })

		a.service.confirmSasVerification(b.uuid, epAB)
		awaitUntil {
			runBlocking {
				a.nodeDao.getNodeById(b.uuid)?.trustStatus == "VerifiedSAS" &&
					b.nodeDao.getNodeById(a.uuid)?.trustStatus == "VerifiedSAS"
			} &&
				a.service.isEndpointAuthenticated(epAB) &&
				b.service.isEndpointAuthenticated(epBA)
		}
	}

	@Test
	fun oneHopSasHappyPath_persistsVerifiedSasWithRealNamesAndEnablesBidirectionalChat() = runBlocking {
		val a = network.createNode("Alice Real", "00000000-0000-0000-0000-000000000301")
		val b = network.createNode("Bob Real", "00000000-0000-0000-0000-000000000302")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		runFullSasHandshake(a, b)

		val nodeBOnA = a.nodeDao.getNodeById(b.uuid)
		val nodeAOnB = b.nodeDao.getNodeById(a.uuid)
		assertEquals("Bob Real", nodeBOnA?.displayName)
		assertEquals("Alice Real", nodeAOnB?.displayName)
		assertEquals(b.keyStore.publicKeyBase64, nodeBOnA?.publicKey)
		assertEquals(a.keyStore.publicKeyBase64, nodeAOnB?.publicKey)
		assertNotNull(a.keyStore.getRatchetState(b.uuid))
		assertNotNull(b.keyStore.getRatchetState(a.uuid))

		val peerB = PeerRepository.peers.value.firstOrNull { it.uuid == b.uuid }
		val peerA = PeerRepository.peers.value.firstOrNull { it.uuid == a.uuid }
		assertEquals("Bob Real", peerB?.displayName)
		assertEquals(true, peerB?.isVerified)
		assertEquals("Alice Real", peerA?.displayName)
		assertEquals(true, peerA?.isVerified)

		a.service.sendEncryptedMessage(b.uuid, "sas-hello-from-alice")
		awaitUntil { b.messageDao.allMessages().any { it.content == "sas-hello-from-alice" } }
		awaitUntil { a.messageDao.allMessages().any { it.content == "sas-hello-from-alice" && it.status == "DELIVERED" } }

		b.service.sendEncryptedMessage(a.uuid, "sas-reply-from-bob")
		awaitUntil { a.messageDao.allMessages().any { it.content == "sas-reply-from-bob" } }
		awaitUntil { b.messageDao.allMessages().any { it.content == "sas-reply-from-bob" && it.status == "DELIVERED" } }
	}

	@Test
	fun simultaneousSasInitiation_tieBreaksDeterministicallyToSingleMatchingSas() = runBlocking {
		// a.uuid < b.uuid: A must retain its initiator keypair and ignore B's init; B must yield and reply
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000311")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000312")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!

		network.packetInterceptor = { trace ->
			if (trace.outerType == PayloadType.KeyExchange) InterceptAction.Hold else InterceptAction.Deliver
		}

		a.service.startKeyExchange(epAB)
		b.service.startKeyExchange(epBA)
		awaitUntil {
			network.heldPackets.size == 2 &&
				a.service.activeLocalKeyPairCount() == 1 &&
				b.service.activeLocalKeyPairCount() == 1
		}

		// Deliver B's init -> A first: A (smaller UUID) must reject it cleanly without opening SAS or dropping kpA
		val bToAInitIndex = network.heldPackets.indexOfFirst { it.targetNode.uuid == a.uuid }
		network.releaseHeldPacket(bToAInitIndex)
		awaitUntil { !network.hasInFlightDeliveries() }
		Thread.sleep(60)

		assertNull(PeerRepository.activeSasVerification.value)
		assertEquals(1, a.service.activeLocalKeyPairCount())
		assertTrue(network.heldPackets.size == 1)

		// Deliver A's init -> B while holding B's reply -> A so we capture B's SAS first
		network.releaseHeldPacket(0)
		awaitUntil {
			network.heldPackets.size == 1 &&
				PeerRepository.activeSasVerification.value?.let {
					it.peerUuid == a.uuid && it.endpointId == epBA
				} == true
		}
		assertEquals(0, b.service.activeLocalKeyPairCount())
		val sasOnB = PeerRepository.activeSasVerification.value!!.sasCode

		PeerRepository.clearSasVerification()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)

		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == b.uuid && it.endpointId == epAB
			} == true
		}
		val sasOnA = PeerRepository.activeSasVerification.value!!.sasCode
		assertEquals(sasOnB, sasOnA)

		b.service.confirmSasVerification(a.uuid, epBA)
		a.service.confirmSasVerification(b.uuid, epAB)
		awaitUntil {
			runBlocking {
				a.nodeDao.getNodeById(b.uuid)?.trustStatus == "VerifiedSAS" &&
					b.nodeDao.getNodeById(a.uuid)?.trustStatus == "VerifiedSAS"
			}
		}

		a.service.sendEncryptedMessage(b.uuid, "post-tiebreak-chat")
		awaitUntil { b.messageDao.allMessages().any { it.content == "post-tiebreak-chat" } }
	}

	@Test
	fun sasCryptographicRejections_tamperedSigInvalidEcKeyMismatchedIdentityAndAlreadyVerified() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000321")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000322")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!
		val cbOnB = b.transport.endpointPayloadCallbacks[epBA]!!
		val cbOnA = a.transport.endpointPayloadCallbacks[epAB]!!

		// 1a. Tampered KeyExchange ECDSA signature -> rejected cleanly on B, no SAS dialog
		val ephValid = CryptoManager.generateEcKeyPair()
		val signedKex = TestPacketBuilders.buildSignedKeyExchange(
			senderUuid = a.uuid,
			targetUuid = b.uuid,
			signerKeyPair = a.keyStore.identityKeyPair,
			isReply = false,
			ephPubBytes = ephValid.public.encoded
		)
		val tamperedSigKex = signedKex.copyOf().apply {
			this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
		}
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(tamperedSigKex))
		Thread.sleep(60)
		assertNull(PeerRepository.activeSasVerification.value)
		assertFalse(b.service.hasActiveSessionKey(a.uuid))

		// 1b. Valid ECDSA signature over invalid/corrupted EC ephemeral key -> rejected cleanly on B, no reply sent
		val invalidEcPub = ephValid.public.encoded.copyOf().apply {
			this[lastIndex] = (this[lastIndex].toInt() xor 0x01).toByte()
		}
		val validSigBadEcKex = TestPacketBuilders.buildSignedKeyExchange(
			senderUuid = a.uuid,
			targetUuid = b.uuid,
			signerKeyPair = a.keyStore.identityKeyPair,
			isReply = false,
			ephPubBytes = invalidEcPub
		)
		network.traces.clear()
		cbOnB.onPayloadReceived(epBA, Payload.fromBytes(validSigBadEcKex))
		Thread.sleep(60)
		assertNull(PeerRepository.activeSasVerification.value)
		assertFalse(b.service.hasActiveSessionKey(a.uuid))
		assertTrue(network.traces.none { it.outerType == PayloadType.KeyExchange })

		// 2. IdentityAnnounce tampered HMAC and identity public key mismatch against KeyExchange
		val capturedEphA = AtomicReference<ByteArray?>(null)
		network.packetInterceptor = { trace ->
			if (trace.fromUuid == a.uuid && trace.toUuid == b.uuid && trace.outerType == PayloadType.KeyExchange) {
				// Parse ephPub from KeyExchange: [1B type][1B isReply][2B ephLen][eph]
				val ephLen = ByteBuffer.wrap(trace.bytes, 2, 2).short.toInt() and 0xFFFF
				capturedEphA.set(trace.bytes.copyOfRange(4, 4 + ephLen))
				InterceptAction.Drop // Isolate B so our test crafts reply + IdentityAnnounce directly with known sessionKey
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		awaitUntil { capturedEphA.get() != null && a.service.activeLocalKeyPairCount() == 1 }

		val ephB = CryptoManager.generateEcKeyPair()
		val sessionKey = CryptoManager.deriveSharedSecret(ephB.private, capturedEphA.get()!!)
		val replyFromB = TestPacketBuilders.buildSignedKeyExchange(
			senderUuid = b.uuid,
			targetUuid = a.uuid,
			signerKeyPair = b.keyStore.identityKeyPair,
			isReply = true,
			ephPubBytes = ephB.public.encoded
		)
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(replyFromB))
		awaitUntil {
			PeerRepository.activeSasVerification.value?.let {
				it.peerUuid == b.uuid && it.endpointId == epAB
			} == true
		}

		// 2a. Valid IdentityAnnounce layout with tampered HMAC -> rejected
		val validIdentity = TestPacketBuilders.buildIdentityAnnounce(
			sessionKey = sessionKey,
			identityPubBytes = b.keyStore.getMyIdentityPublicKeyBytes(),
			displayName = "Bob Real"
		)
		val tamperedMacIdentity = validIdentity.copyOf().apply {
			this[lastIndex] = (this[lastIndex].toInt() xor 0xFF).toByte()
		}
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(tamperedMacIdentity))
		Thread.sleep(60)
		assertFalse(a.service.hasPendingPeerIdentity(b.uuid))

		// 2b. Valid HMAC under sessionKey, but different identity public key than authenticated in KeyExchange -> rejected
		val rogueIdKeyPair = CryptoManager.generateEcKeyPair()
		val mismatchedIdentity = TestPacketBuilders.buildIdentityAnnounce(
			sessionKey = sessionKey,
			identityPubBytes = rogueIdKeyPair.public.encoded,
			displayName = "Mallory Spoof"
		)
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(mismatchedIdentity))
		Thread.sleep(60)
		assertFalse(a.service.hasPendingPeerIdentity(b.uuid))

		a.service.confirmSasVerification(b.uuid, epAB)
		Thread.sleep(80)
		assertNull(a.nodeDao.getNodeById(b.uuid))

		// 3. Unsolicited KeyExchange for already-verified peer is rejected without resetting trust or ratchet
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000323")
		network.markVerifiedPair(a, c)
		network.connectAndAwait(a, c, expectAuthenticated = true)

		val rEphA = CryptoManager.generateEcKeyPair()
		val rEphC = CryptoManager.generateEcKeyPair()
		val secret = CryptoManager.deriveSharedSecret(rEphA.private, rEphC.public.encoded)
		a.keyStore.storeRatchetState(
			c.uuid,
			CryptoManager.initRatchetSymmetric(secret, rEphA, rEphC.public.encoded, a.uuid < c.uuid)
		)
		c.keyStore.storeRatchetState(
			a.uuid,
			CryptoManager.initRatchetSymmetric(secret, rEphC, rEphA.public.encoded, c.uuid < a.uuid)
		)
		a.service.sendEncryptedMessage(c.uuid, "before-unsolicited-kex")
		awaitUntil { c.messageDao.allMessages().any { it.content == "before-unsolicited-kex" } }

		val ratchetBefore = c.keyStore.getRatchetState(a.uuid)!!
		val nodeBefore = c.nodeDao.getNodeById(a.uuid)!!
		val unsolicitedKex = TestPacketBuilders.buildSignedKeyExchange(
			senderUuid = a.uuid,
			targetUuid = c.uuid,
			signerKeyPair = a.keyStore.identityKeyPair,
			isReply = false,
			ephPubBytes = CryptoManager.generateEcKeyPair().public.encoded
		)
		val epCA = c.service.connectedEndpointFor(a.uuid)!!
		c.transport.endpointPayloadCallbacks[epCA]!!.onPayloadReceived(epCA, Payload.fromBytes(unsolicitedKex))
		Thread.sleep(80)

		assertNull(PeerRepository.activeSasVerification.value)
		assertEquals(nodeBefore.trustStatus, c.nodeDao.getNodeById(a.uuid)?.trustStatus)
		assertEquals(nodeBefore.publicKey, c.nodeDao.getNodeById(a.uuid)?.publicKey)
		val ratchetAfter = c.keyStore.getRatchetState(a.uuid)!!
		assertEquals(ratchetBefore.recvCount, ratchetAfter.recvCount)
		assertArrayEquals(ratchetBefore.rootKey, ratchetAfter.rootKey)
	}

	@Test
	fun midSasDisconnectAndReject_clearsSasStateAndAllowsCleanRepairing() = runBlocking {
		// Part A: Disconnect mid-SAS (after A sends IdentityAnnounce so B also holds pendingPeerIdentities)
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000331")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000332")
		network.connectAndAwait(a, b, expectAuthenticated = false)

		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		val epBA = b.service.connectedEndpointFor(a.uuid)!!

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == b.uuid &&
				trace.toUuid == a.uuid &&
				trace.outerType == PayloadType.KeyExchange &&
				trace.bytes.getOrNull(1) == 1.toByte()
			) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		a.service.startKeyExchange(epAB)
		awaitUntil { network.heldPackets.size == 1 && PeerRepository.activeSasVerification.value != null }
		PeerRepository.clearSasVerification()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)
		awaitUntil { PeerRepository.activeSasVerification.value?.peerUuid == b.uuid }

		a.service.confirmSasVerification(b.uuid, epAB)
		awaitUntil { b.service.hasPendingPeerIdentity(a.uuid) }
		assertTrue(b.service.hasActiveSessionKey(a.uuid))
		assertTrue(a.service.hasActiveSessionKey(b.uuid))
		PeerRepository.showSASVerification(a.uuid, epBA, "123456")

		a.transport.disconnectFromEndpoint(epAB)
		awaitUntil {
			a.service.connectedEndpointFor(b.uuid) == null &&
				b.service.connectedEndpointFor(a.uuid) == null
		}

		assertNull(PeerRepository.activeSasVerification.value)
		assertFalse(a.service.hasActiveSessionKey(b.uuid))
		assertFalse(b.service.hasActiveSessionKey(a.uuid))
		assertFalse(a.service.hasPendingPeerIdentity(b.uuid))
		assertFalse(b.service.hasPendingPeerIdentity(a.uuid))

		network.connectAndAwait(a, b, expectAuthenticated = false)
		runFullSasHandshake(a, b)
		assertEquals("VerifiedSAS", a.nodeDao.getNodeById(b.uuid)?.trustStatus)
		assertEquals("VerifiedSAS", b.nodeDao.getNodeById(a.uuid)?.trustStatus)

		// Part B: Reject mid-SAS without disconnecting, then re-pair cleanly
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000333")
		val d = network.createNode("Dave", "00000000-0000-0000-0000-000000000334")
		c.service.unsolicitedKexCooldownMs = 50L
		d.service.unsolicitedKexCooldownMs = 50L
		network.connectAndAwait(c, d, expectAuthenticated = false)

		val epCD = c.service.connectedEndpointFor(d.uuid)!!
		val epDC = d.service.connectedEndpointFor(c.uuid)!!

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == d.uuid &&
				trace.toUuid == c.uuid &&
				trace.outerType == PayloadType.KeyExchange &&
				trace.bytes.getOrNull(1) == 1.toByte()
			) {
				InterceptAction.Hold
			} else {
				InterceptAction.Deliver
			}
		}

		c.service.startKeyExchange(epCD)
		awaitUntil { network.heldPackets.size == 1 && PeerRepository.activeSasVerification.value != null }
		PeerRepository.clearSasVerification()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)
		awaitUntil { PeerRepository.activeSasVerification.value?.peerUuid == d.uuid }

		c.service.confirmSasVerification(d.uuid, epCD)
		awaitUntil { d.service.hasPendingPeerIdentity(c.uuid) }
		assertTrue(d.service.hasActiveSessionKey(c.uuid))
		assertTrue(c.service.hasActiveSessionKey(d.uuid))

		d.service.rejectSasVerification(c.uuid, epDC)
		c.service.rejectSasVerification(d.uuid, epCD)

		assertNull(PeerRepository.activeSasVerification.value)
		assertFalse(c.service.hasActiveSessionKey(d.uuid))
		assertFalse(d.service.hasActiveSessionKey(c.uuid))
		assertFalse(c.service.hasPendingPeerIdentity(d.uuid))
		assertFalse(d.service.hasPendingPeerIdentity(c.uuid))
		assertNull(c.nodeDao.getNodeById(d.uuid))
		assertNull(d.nodeDao.getNodeById(c.uuid))

		Thread.sleep(60)
		runFullSasHandshake(c, d)
		assertEquals("VerifiedSAS", c.nodeDao.getNodeById(d.uuid)?.trustStatus)
		assertEquals("VerifiedSAS", d.nodeDao.getNodeById(c.uuid)?.trustStatus)
	}

	@Test
	fun connectionAndAuthHardening_rejectsDuplicateSelfInvalidUuidAndTimesOutUnresponsiveAuth() = runBlocking {
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000341")
		val b = network.createNode("Bob", "00000000-0000-0000-0000-000000000342")
		network.markVerifiedPair(a, b)
		network.connectAndAwait(a, b, expectAuthenticated = true)
		val originalEpAB = a.service.connectedEndpointFor(b.uuid)!!

		val advCallback = a.transport.advertisingCallback!!
		@Suppress("DEPRECATION")
		val dupInfo = ConnectionInfo(b.uuid, "tok-dup", true)
		@Suppress("DEPRECATION")
		val selfInfo = ConnectionInfo(a.uuid, "tok-self", true)
		@Suppress("DEPRECATION")
		val upperInfo = ConnectionInfo("00000000-0000-0000-0000-00000000034F", "tok-up", true)
		@Suppress("DEPRECATION")
		val badInfo = ConnectionInfo("not-a-canonical-uuid", "tok-bad", true)
		advCallback.onConnectionInitiated("ep-dup-b", dupInfo)
		advCallback.onConnectionInitiated("ep-self", selfInfo)
		advCallback.onConnectionInitiated("ep-upper", upperInfo)
		advCallback.onConnectionInitiated("ep-bad", badInfo)

		assertTrue("ep-dup-b" in a.transport.rejectedEndpoints)
		assertTrue("ep-self" in a.transport.rejectedEndpoints)
		assertTrue("ep-upper" in a.transport.rejectedEndpoints)
		assertTrue("ep-bad" in a.transport.rejectedEndpoints)
		assertEquals(originalEpAB, a.service.connectedEndpointFor(b.uuid))
		assertTrue(a.service.isEndpointAuthenticated(originalEpAB))

		// Auth challenge timeout disconnects unresponsive verified peer C cleanly
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000343")
		network.markVerifiedPair(a, c)
		a.service.authChallengeTimeoutMs = 150L

		network.packetInterceptor = { trace ->
			if (trace.fromUuid == c.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse) {
				InterceptAction.Drop
			} else {
				InterceptAction.Deliver
			}
		}

		network.connectAndAwait(a, c, expectAuthenticated = false)
		val epAC = a.service.connectedEndpointFor(c.uuid)!!
		awaitUntil { a.service.isAuthInProgress(epAC) }

		// Flood queued during authInProgress must also be cleaned up on timeout
		val queuedBeacon = TestPacketBuilders.buildFloodEnvelope(
			packetId = 99901L,
			ttl = 4,
			innerPayload = TestPacketBuilders.buildSignedPresenceBeacon(c.uuid, "Charlie", System.currentTimeMillis(), c.keyStore)
		)
		a.transport.endpointPayloadCallbacks[epAC]!!.onPayloadReceived(epAC, Payload.fromBytes(queuedBeacon))
		assertEquals(1, a.service.pendingFloodQueueSize(epAC))

		awaitUntil(timeoutMs = 2000L) { a.service.connectedEndpointFor(c.uuid) == null }
		assertFalse(a.service.isEndpointAuthenticated(epAC))
		assertFalse(a.service.isAuthInProgress(epAC))
		assertEquals(0, a.service.pendingFloodQueueSize(epAC))
	}

	@Test
	fun pendingFloodQueue_dedupsCapsAt20AndFlushesInPriorityOrderOnVerifyResponse() = runBlocking {
		// a.uuid > c.uuid so MultiHopKeyExchange(isReply=false from C) initializes ratchet immediately once C is verified
		val a = network.createNode("Alice", "00000000-0000-0000-0000-000000000359")
		val b = network.createNode("Bridge", "00000000-0000-0000-0000-000000000352")
		val c = network.createNode("Charlie", "00000000-0000-0000-0000-000000000351")
		val d = network.createNode("Dave", "00000000-0000-0000-0000-000000000354")
		val unknownPeerUuid = "00000000-0000-0000-0000-000000000358"

		network.markVerifiedPair(a, b)
		network.markVerifiedPair(a, d)
		network.markVerifiedPair(b, c)
		network.connectAndAwait(a, d, expectAuthenticated = true)

		// Verify priority flush: queue in reverse order (Beacon [2] -> MultiHopKex [1] -> MutualVerifyResponse [0])
		val capturedChallengeA = AtomicBoolean(false)
		network.packetInterceptor = { trace ->
			when {
				trace.fromUuid == a.uuid && trace.toUuid == b.uuid && trace.outerType == PayloadType.VerifyChallenge -> {
					capturedChallengeA.set(true)
					InterceptAction.Deliver
				}
				trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse -> {
					InterceptAction.Hold
				}
				else -> InterceptAction.Deliver
			}
		}

		network.connectAndAwait(a, b, expectAuthenticated = false)
		val epAB = a.service.connectedEndpointFor(b.uuid)!!
		awaitUntil { capturedChallengeA.get() && a.service.isAuthInProgress(epAB) && network.heldPackets.size == 1 }

		// Put pendingMutualVerifications[c.uuid] on A (note D isn't connected to C, so only B's queued MVResponse can vouch)
		a.service.verifyPeer(c.uuid)
		Thread.sleep(50)

		val cbOnA = a.transport.endpointPayloadCallbacks[epAB]!!
		val now = System.currentTimeMillis()
		val beaconEnv = TestPacketBuilders.buildFloodEnvelope(
			packetId = 1001L,
			ttl = 4,
			innerPayload = TestPacketBuilders.buildSignedPresenceBeacon(unknownPeerUuid, "UnknownX", now)
		)
		val ephC = CryptoManager.generateEcKeyPair()
		val mhKexEnv = TestPacketBuilders.buildFloodEnvelope(
			packetId = 1002L,
			ttl = 4,
			innerPayload = TestPacketBuilders.buildSignedMultiHopKeyExchange(
				sender = c,
				targetUuid = a.uuid,
				isReply = false,
				timestamp = now + 1,
				ephPubBytes = ephC.public.encoded
			)
		)
		val mvRespEnv = TestPacketBuilders.buildFloodEnvelope(
			packetId = 1003L,
			ttl = 4,
			innerPayload = TestPacketBuilders.buildSignedMutualVerifyResponse(
				requesterUuid = a.uuid,
				bridgeUuid = b.uuid,
				targetUuid = c.uuid,
				targetPubKeyBase64 = c.keyStore.publicKeyBase64,
				timestamp = now + 2,
				bridgeSigner = b.keyStore
			)
		)

		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(beaconEnv))
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(beaconEnv)) // duplicate packetId 1001L must dedup
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(mhKexEnv))
		cbOnA.onPayloadReceived(epAB, Payload.fromBytes(mvRespEnv))
		assertEquals(3, a.service.pendingFloodQueueSize(epAB))

		network.traces.clear()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)

		awaitUntil {
			a.service.isEndpointAuthenticated(epAB) &&
				runBlocking { a.nodeDao.getNodeById(c.uuid)?.trustStatus } == "VerifiedMutual" &&
				a.keyStore.getRatchetState(c.uuid) != null &&
				PeerRepository.peers.value.any { it.uuid == unknownPeerUuid }
		}
		assertEquals(0, a.service.pendingFloodQueueSize(epAB))

		// Verify flushed packets were processed & relayed to D in strict priority order: MVResponse -> MHKex -> PresenceBeacon
		val aToDRelays = network.traces.filter {
			it.fromUuid == a.uuid && it.toUuid == d.uuid &&
				it.floodPacketId in setOf(1001L, 1002L, 1003L)
		}
		assertEquals(
			listOf(
				PayloadType.MutualVerifyResponse,
				PayloadType.MultiHopKeyExchange,
				PayloadType.PresenceBeacon
			),
			aToDRelays.map { it.innerType }
		)

		// Now verify 20-item queue cap on reconnect while authInProgress
		a.transport.disconnectFromEndpoint(epAB)
		awaitUntil { a.service.connectedEndpointFor(b.uuid) == null && !network.hasInFlightDeliveries() }

		val secondChallengeSent = AtomicBoolean(false)
		network.packetInterceptor = { trace ->
			when {
				trace.fromUuid == a.uuid && trace.toUuid == b.uuid && trace.outerType == PayloadType.VerifyChallenge -> {
					secondChallengeSent.set(true)
					InterceptAction.Deliver
				}
				trace.fromUuid == b.uuid && trace.toUuid == a.uuid && trace.outerType == PayloadType.VerifyResponse -> {
					InterceptAction.Hold
				}
				else -> InterceptAction.Deliver
			}
		}

		network.connectAndAwait(a, b, expectAuthenticated = false)
		val epAB2 = a.service.connectedEndpointFor(b.uuid)!!
		awaitUntil { secondChallengeSent.get() && a.service.isAuthInProgress(epAB2) && network.heldPackets.size == 1 }

		val cbOnA2 = a.transport.endpointPayloadCallbacks[epAB2]!!
		for (i in 1..25) {
			val env = TestPacketBuilders.buildFloodEnvelope(
				packetId = 2000L + i,
				ttl = 4,
				innerPayload = TestPacketBuilders.buildSignedPresenceBeacon(unknownPeerUuid, "CapTest", now + 100 + i)
			)
			cbOnA2.onPayloadReceived(epAB2, Payload.fromBytes(env))
		}
		assertEquals(20, a.service.pendingFloodQueueSize(epAB2))

		network.traces.clear()
		network.packetInterceptor = { InterceptAction.Deliver }
		network.releaseHeldPacket(0)

		awaitUntil { a.service.isEndpointAuthenticated(epAB2) && !network.hasInFlightDeliveries() }
		assertEquals(0, a.service.pendingFloodQueueSize(epAB2))

		val relayedCapIds = network.traces.filter {
			it.fromUuid == a.uuid && it.toUuid == d.uuid && (it.floodPacketId ?: 0L) in 2001L..2025L
		}.mapNotNull { it.floodPacketId }
		assertEquals((2001L..2020L).toList(), relayedCapIds)
	}
}

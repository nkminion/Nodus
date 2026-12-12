package com.nkminion.nodus.crypto

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.Signature
import javax.crypto.AEADBadTagException

class CryptoManagerTest {

	private fun signEcdsa(keyPair: java.security.KeyPair, data: ByteArray): ByteArray {
		val signature = Signature.getInstance("SHA256withECDSA")
		signature.initSign(keyPair.private)
		signature.update(data)
		return signature.sign()
	}

	private fun flipBit(bytes: ByteArray, byteIndex: Int, bitMask: Int = 0x01): ByteArray {
		return bytes.copyOf().apply {
			this[byteIndex] = (this[byteIndex].toInt() xor bitMask).toByte()
		}
	}

	private fun initRatchetPair(
		initializedFromReplyA: Boolean = false,
		initializedFromReplyB: Boolean = false
	): Pair<RatchetState, RatchetState> {
		val aliceEph = CryptoManager.generateEcKeyPair()
		val bobEph = CryptoManager.generateEcKeyPair()
		val secretA = CryptoManager.deriveSharedSecret(aliceEph.private, bobEph.public.encoded)
		val secretB = CryptoManager.deriveSharedSecret(bobEph.private, aliceEph.public.encoded)
		assertArrayEquals(secretA, secretB)

		val aliceState = CryptoManager.initRatchetSymmetric(
			sharedSecret = secretA,
			myInitialEcdhKeyPair = aliceEph,
			peerInitialEcdhPub = bobEph.public.encoded,
			isLexicographicallySmaller = true,
			initializedFromReply = initializedFromReplyA
		)
		val bobState = CryptoManager.initRatchetSymmetric(
			sharedSecret = secretB,
			myInitialEcdhKeyPair = bobEph,
			peerInitialEcdhPub = aliceEph.public.encoded,
			isLexicographicallySmaller = false,
			initializedFromReply = initializedFromReplyB
		)
		return aliceState to bobState
	}

	// --- ECDSA & ECDH ---

	@Test
	fun ecdsa_validSignAndVerifyRoundTrip_succeeds() {
		val keyPair = CryptoManager.generateEcKeyPair()
		val payloads = listOf(
			"NODUS_KEX_V1:peerA:peerB:0".toByteArray(Charsets.UTF_8),
			ByteArray(0),
			"UTF-8 payload with emoji 🔐 and multibyte chars 日本語".toByteArray(Charsets.UTF_8)
		)

		for (payload in payloads) {
			val signature = signEcdsa(keyPair, payload)
			assertTrue(
				"Expected valid ECDSA signature to verify",
				CryptoManager.verifySignature(keyPair.public.encoded, payload, signature)
			)
		}
	}

	@Test
	fun ecdsa_tamperedData_isRejected() {
		val keyPair = CryptoManager.generateEcKeyPair()
		val payload = "NODUS_AUTH_V1:alice:bob:nonce-12345".toByteArray(Charsets.UTF_8)
		val signature = signEcdsa(keyPair, payload)

		val tamperedBit = flipBit(payload, payload.size / 2)
		val appended = payload + byteArrayOf(0x00)

		assertFalse(CryptoManager.verifySignature(keyPair.public.encoded, tamperedBit, signature))
		assertFalse(CryptoManager.verifySignature(keyPair.public.encoded, appended, signature))
	}

	@Test
	fun ecdsa_tamperedSignatureWrongKeyAndMalformedInputs_areRejected() {
		val alice = CryptoManager.generateEcKeyPair()
		val mallory = CryptoManager.generateEcKeyPair()
		val payload = "NODUS_MHKEX_V1:alice:bob:123456789".toByteArray(Charsets.UTF_8)
		val signature = signEcdsa(alice, payload)

		val tamperedSig = flipBit(signature, signature.lastIndex)
		val truncatedSig = signature.copyOf(signature.size - 1)

		assertFalse(CryptoManager.verifySignature(alice.public.encoded, payload, tamperedSig))
		assertFalse(CryptoManager.verifySignature(alice.public.encoded, payload, truncatedSig))
		assertFalse(CryptoManager.verifySignature(alice.public.encoded, payload, ByteArray(0)))
		assertFalse(CryptoManager.verifySignature(mallory.public.encoded, payload, signature))
		assertFalse(CryptoManager.verifySignature(ByteArray(0), payload, signature))
		assertFalse(CryptoManager.verifySignature(byteArrayOf(1, 2, 3, 4), payload, signature))
	}

	@Test
	fun ecdh_sharedSecretSymmetry_andDistinctKeys() {
		val alice = CryptoManager.generateEcKeyPair()
		val bob = CryptoManager.generateEcKeyPair()
		val charlie = CryptoManager.generateEcKeyPair()

		val secretAB = CryptoManager.deriveSharedSecret(alice.private, bob.public.encoded)
		val secretBA = CryptoManager.deriveSharedSecret(bob.private, alice.public.encoded)
		val secretAC = CryptoManager.deriveSharedSecret(alice.private, charlie.public.encoded)

		assertEquals(32, secretAB.size)
		assertArrayEquals(secretAB, secretBA)
		assertFalse(secretAB.contentEquals(secretAC))
	}

	@Test
	fun ecdh_invalidAndCorruptedPublicKeys_areRejected() {
		val alice = CryptoManager.generateEcKeyPair()
		val bob = CryptoManager.generateEcKeyPair()
		val validPub = bob.public.encoded

		assertThrows(GeneralSecurityException::class.java) {
			CryptoManager.deriveSharedSecret(alice.private, ByteArray(0))
		}
		assertThrows(GeneralSecurityException::class.java) {
			CryptoManager.deriveSharedSecret(alice.private, ByteArray(32) { 0x5A })
		}
		assertThrows(GeneralSecurityException::class.java) {
			CryptoManager.deriveSharedSecret(alice.private, validPub.copyOf(validPub.size - 1))
		}
		// Corrupt the Y coordinate of the uncompressed secp256r1 point inside the valid X.509 wrapper
		val offCurvePub = flipBit(validPub, validPub.lastIndex, 0x01)
		assertThrows(GeneralSecurityException::class.java) {
			CryptoManager.deriveSharedSecret(alice.private, offCurvePub)
		}
	}

	@Test
	fun sessionMac_validAndTamperedVerification() {
		val alice = CryptoManager.generateEcKeyPair()
		val bob = CryptoManager.generateEcKeyPair()
		val sessionKey = CryptoManager.deriveSharedSecret(alice.private, bob.public.encoded)
		val otherKey = flipBit(sessionKey, 0)
		val data = "identity-announce-body".toByteArray(Charsets.UTF_8)

		val mac = CryptoManager.computeSessionMac(sessionKey, data)
		assertEquals(32, mac.size)
		assertTrue(CryptoManager.verifySessionMac(sessionKey, data, mac))
		assertFalse(CryptoManager.verifySessionMac(sessionKey, flipBit(data, 0), mac))
		assertFalse(CryptoManager.verifySessionMac(sessionKey, data, flipBit(mac, 0)))
		assertFalse(CryptoManager.verifySessionMac(otherKey, data, mac))
	}

	// --- SAS Generation ---

	@Test
	fun sasCode_alwaysMatchesSixDigitFormatAndIsDeterministic() {
		val sixDigitPattern = Regex("^[0-9]{6}$")
		repeat(20) {
			val ephA = CryptoManager.generateEcKeyPair()
			val ephB = CryptoManager.generateEcKeyPair()
			val idA = CryptoManager.generateEcKeyPair()
			val idB = CryptoManager.generateEcKeyPair()
			val secret = CryptoManager.deriveSharedSecret(ephA.private, ephB.public.encoded)

			val sas1 = CryptoManager.generateSasCode(
				ephA.public.encoded,
				ephB.public.encoded,
				idA.public.encoded,
				idB.public.encoded,
				secret
			)
			val sas2 = CryptoManager.generateSasCode(
				ephA.public.encoded,
				ephB.public.encoded,
				idA.public.encoded,
				idB.public.encoded,
				secret
			)

			assertTrue("SAS '$sas1' must be exactly 6 digits", sixDigitPattern.matches(sas1))
			assertEquals(sas1, sas2)
		}
	}

	@Test
	fun sasCode_isExactSymmetricBetweenPeersRegardlessOfOrdering() {
		val ephA = CryptoManager.generateEcKeyPair()
		val ephB = CryptoManager.generateEcKeyPair()
		val idA = CryptoManager.generateEcKeyPair()
		val idB = CryptoManager.generateEcKeyPair()
		val secretAB = CryptoManager.deriveSharedSecret(ephA.private, ephB.public.encoded)
		val secretBA = CryptoManager.deriveSharedSecret(ephB.private, ephA.public.encoded)

		val sasAlice = CryptoManager.generateSasCode(
			myPubKey = ephA.public.encoded,
			peerPubKey = ephB.public.encoded,
			myIdentityPub = idA.public.encoded,
			peerIdentityPub = idB.public.encoded,
			sharedSecret = secretAB
		)
		val sasBob = CryptoManager.generateSasCode(
			myPubKey = ephB.public.encoded,
			peerPubKey = ephA.public.encoded,
			myIdentityPub = idB.public.encoded,
			peerIdentityPub = idA.public.encoded,
			sharedSecret = secretBA
		)
		assertEquals(sasAlice, sasBob)

		// Also verify tie-case when both material vectors are equal
		val identicalSas = CryptoManager.generateSasCode(
			myPubKey = ephA.public.encoded,
			peerPubKey = ephA.public.encoded,
			myIdentityPub = idA.public.encoded,
			peerIdentityPub = idA.public.encoded,
			sharedSecret = secretAB
		)
		assertTrue(Regex("^[0-9]{6}$").matches(identicalSas))
	}

	@Test
	fun sasCode_isSensitiveToSingleBitFlipInAnyInput() {
		val ephA = CryptoManager.generateEcKeyPair().public.encoded
		val ephB = CryptoManager.generateEcKeyPair().public.encoded
		val idA = CryptoManager.generateEcKeyPair().public.encoded
		val idB = CryptoManager.generateEcKeyPair().public.encoded
		val kpA = CryptoManager.generateEcKeyPair()
		val kpB = CryptoManager.generateEcKeyPair()
		val secret = CryptoManager.deriveSharedSecret(kpA.private, kpB.public.encoded)

		val baseline = CryptoManager.generateSasCode(ephA, ephB, idA, idB, secret)

		assertNotEquals(
			"Flipping 1 bit in my ephemeral key must change SAS",
			baseline,
			CryptoManager.generateSasCode(flipBit(ephA, ephA.lastIndex), ephB, idA, idB, secret)
		)
		assertNotEquals(
			"Flipping 1 bit in peer ephemeral key must change SAS",
			baseline,
			CryptoManager.generateSasCode(ephA, flipBit(ephB, ephB.lastIndex), idA, idB, secret)
		)
		assertNotEquals(
			"Flipping 1 bit in my identity key must change SAS",
			baseline,
			CryptoManager.generateSasCode(ephA, ephB, flipBit(idA, idA.lastIndex), idB, secret)
		)
		assertNotEquals(
			"Flipping 1 bit in peer identity key must change SAS",
			baseline,
			CryptoManager.generateSasCode(ephA, ephB, idA, flipBit(idB, idB.lastIndex), secret)
		)
		assertNotEquals(
			"Flipping 1 bit in shared secret must change SAS",
			baseline,
			CryptoManager.generateSasCode(ephA, ephB, idA, idB, flipBit(secret, secret.lastIndex))
		)
	}

	// --- Double Ratchet ---

	@Test
	fun ratchet_pingPongAcrossMultipleDhTurns_andCharLimit() {
		var (alice, bob) = initRatchetPair()
		val initialAliceDh = alice.dhsPublic
		val initialBobDh = bob.dhsPublic

		// Turn 1: Alice sends 2 messages (Alice performs DH ratchet on first message)
		val (a1, pkt1) = CryptoManager.ratchetEncrypt(alice, "hello bob 1")
		alice = a1
		assertFalse(alice.dhsPublic.contentEquals(initialAliceDh))
		assertEquals(1, alice.sendCount)
		assertEquals(0, alice.prevChainLen)

		val (a2, pkt2) = CryptoManager.ratchetEncrypt(alice, "hello bob 2")
		alice = a2
		assertEquals(2, alice.sendCount)

		val (b1, dec1) = CryptoManager.ratchetDecrypt(bob, pkt1)
		bob = b1
		assertEquals("hello bob 1", dec1)
		assertTrue(bob.needsDhRatchet)
		val (b2, dec2) = CryptoManager.ratchetDecrypt(bob, pkt2)
		bob = b2
		assertEquals("hello bob 2", dec2)
		assertEquals(2, bob.recvCount)

		// Turn 2: Bob replies (Bob performs DH ratchet)
		val (b3, pkt3) = CryptoManager.ratchetEncrypt(bob, "hi alice 1")
		bob = b3
		assertFalse(bob.dhsPublic.contentEquals(initialBobDh))
		val bobDhTurn2 = bob.dhsPublic
		assertEquals(1, bob.sendCount)

		val (a3, dec3) = CryptoManager.ratchetDecrypt(alice, pkt3)
		alice = a3
		assertEquals("hi alice 1", dec3)
		assertTrue(alice.needsDhRatchet)

		// Turn 3: Alice replies (prevChainLen must capture Alice's 2 sent messages from Turn 1)
		val exactLimitMsg = "x".repeat(CryptoManager.CHAR_LIMIT)
		val (a4, pkt4) = CryptoManager.ratchetEncrypt(alice, exactLimitMsg)
		alice = a4
		assertEquals(2, alice.prevChainLen)
		assertEquals(1, alice.sendCount)

		val (b4, dec4) = CryptoManager.ratchetDecrypt(bob, pkt4)
		bob = b4
		assertEquals(exactLimitMsg, dec4)

		// Turn 4: Bob replies with over-limit message -> truncated to CHAR_LIMIT
		val overLimitMsg = "y".repeat(CryptoManager.CHAR_LIMIT + 20)
		val (b5, pkt5) = CryptoManager.ratchetEncrypt(bob, overLimitMsg)
		bob = b5
		assertFalse(bob.dhsPublic.contentEquals(bobDhTurn2))

		val (a5, dec5) = CryptoManager.ratchetDecrypt(alice, pkt5)
		alice = a5
		assertEquals("y".repeat(CryptoManager.CHAR_LIMIT), dec5)
	}

	@Test
	fun ratchet_simultaneousFirstMessages_bothPeersSendBeforeReceiving() {
		var (alice, bob) = initRatchetPair()

		// Both Alice (smaller = true) and Bob (smaller = false) send before receiving anything
		val (a1, pktA1) = CryptoManager.ratchetEncrypt(alice, "alice simultaneous 1")
		val (a2, pktA2) = CryptoManager.ratchetEncrypt(a1, "alice simultaneous 2")
		alice = a2

		val (b1, pktB1) = CryptoManager.ratchetEncrypt(bob, "bob simultaneous 1")
		val (b2, pktB2) = CryptoManager.ratchetEncrypt(b1, "bob simultaneous 2")
		bob = b2

		// Now both receive each other's initial messages
		val (a3, decB1) = CryptoManager.ratchetDecrypt(alice, pktB1)
		val (a4, decB2) = CryptoManager.ratchetDecrypt(a3, pktB2)
		alice = a4
		assertEquals("bob simultaneous 1", decB1)
		assertEquals("bob simultaneous 2", decB2)

		val (b3, decA1) = CryptoManager.ratchetDecrypt(bob, pktA1)
		val (b4, decA2) = CryptoManager.ratchetDecrypt(b3, pktA2)
		bob = b4
		assertEquals("alice simultaneous 1", decA1)
		assertEquals("alice simultaneous 2", decA2)

		// Verify continued bidirectional communication stays in sync after collision
		val (a5, pktA3) = CryptoManager.ratchetEncrypt(alice, "alice follow-up")
		alice = a5
		val (b5, decA3) = CryptoManager.ratchetDecrypt(bob, pktA3)
		bob = b5
		assertEquals("alice follow-up", decA3)

		val (b6, pktB3) = CryptoManager.ratchetEncrypt(bob, "bob follow-up")
		bob = b6
		val (a6, decB3) = CryptoManager.ratchetDecrypt(alice, pktB3)
		alice = a6
		assertEquals("bob follow-up", decB3)
	}

	@Test
	fun ratchet_outOfOrderDelivery_withinSameChainAndAcrossDhTurns() {
		var (alice, bob) = initRatchetPair()

		// 1) Same chain out-of-order: Alice sends 0, 1, 2, 3
		val (a1, m0) = CryptoManager.ratchetEncrypt(alice, "chain1-m0")
		val (a2, m1) = CryptoManager.ratchetEncrypt(a1, "chain1-m1")
		val (a3, m2) = CryptoManager.ratchetEncrypt(a2, "chain1-m2")
		val (a4, m3) = CryptoManager.ratchetEncrypt(a3, "chain1-m3")
		alice = a4

		// Bob receives m3 first (skips 0, 1, 2), then m1, m0, m2
		val (b1, dec3) = CryptoManager.ratchetDecrypt(bob, m3)
		assertEquals("chain1-m3", dec3)
		assertEquals(3, b1.skippedKeys.size)

		val (b2, dec1) = CryptoManager.ratchetDecrypt(b1, m1)
		assertEquals("chain1-m1", dec1)
		assertEquals(2, b2.skippedKeys.size)

		val (b3, dec0) = CryptoManager.ratchetDecrypt(b2, m0)
		assertEquals("chain1-m0", dec0)
		assertEquals(1, b3.skippedKeys.size)

		val (b4, dec2) = CryptoManager.ratchetDecrypt(b3, m2)
		assertEquals("chain1-m2", dec2)
		assertTrue("All skipped keys should be consumed", b4.skippedKeys.isEmpty())
		bob = b4

		// Replay of m1 after its key was consumed must fail
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, m1)
		}

		// 2) Across DH ratchet turns:
		// Bob sends b0, b1; Alice only receives b1 (skipping b0)
		val (b5, bPkt0) = CryptoManager.ratchetEncrypt(bob, "bob-turn-0")
		val (b6, bPkt1) = CryptoManager.ratchetEncrypt(b5, "bob-turn-1")
		bob = b6

		val (a5, decB1) = CryptoManager.ratchetDecrypt(alice, bPkt1)
		alice = a5
		assertEquals("bob-turn-1", decB1)
		assertEquals(1, alice.skippedKeys.size)

		// Alice sends a0, a1, a2 under new DH key; Bob never receives a1 or a2 before next turn
		val (a6, aPkt0) = CryptoManager.ratchetEncrypt(alice, "alice-turn2-0")
		val (a7, aPkt1) = CryptoManager.ratchetEncrypt(a6, "alice-turn2-1")
		val (a8, aPkt2) = CryptoManager.ratchetEncrypt(a7, "alice-turn2-2")
		alice = a8

		// Bob receives aPkt0 only, then replies b2; Alice receives b2 and replies a3, a4 (under new DH key)
		val (b7, decA0) = CryptoManager.ratchetDecrypt(bob, aPkt0)
		assertEquals("alice-turn2-0", decA0)
		val (b8, bPkt2) = CryptoManager.ratchetEncrypt(b7, "bob-turn2-0")
		bob = b8

		val (a9, decB2) = CryptoManager.ratchetDecrypt(alice, bPkt2)
		assertEquals("bob-turn2-0", decB2)
		val (a10, aPkt3) = CryptoManager.ratchetEncrypt(a9, "alice-turn3-0")
		val (a11, aPkt4) = CryptoManager.ratchetEncrypt(a10, "alice-turn3-1")
		alice = a11

		// Now Bob receives aPkt4 FIRST (crosses DH turn while skipping aPkt1, aPkt2 from previous chain AND aPkt3 from new chain)
		val (b9, decA4) = CryptoManager.ratchetDecrypt(bob, aPkt4)
		assertEquals("alice-turn3-1", decA4)
		assertEquals(3, b9.skippedKeys.size)

		// Deliver delayed messages across both DH turns in scrambled order
		val (b10, decA1) = CryptoManager.ratchetDecrypt(b9, aPkt1)
		assertEquals("alice-turn2-1", decA1)

		val (b11, decA3) = CryptoManager.ratchetDecrypt(b10, aPkt3)
		assertEquals("alice-turn3-0", decA3)

		val (b12, decA2) = CryptoManager.ratchetDecrypt(b11, aPkt2)
		assertEquals("alice-turn2-2", decA2)
		assertTrue(b12.skippedKeys.isEmpty())

		// Finally Alice receives delayed bPkt0 from Bob's earlier DH turn
		val (a12, decB0) = CryptoManager.ratchetDecrypt(alice, bPkt0)
		assertEquals("bob-turn-0", decB0)
		assertTrue(a12.skippedKeys.isEmpty())
	}

	@Test
	fun ratchet_maxSkipBoundary_acceptsAt250AndRejectsAt251WithinChain() {
		val (alice, bob) = initRatchetPair()
		val (_, packets) = encryptBatch(alice, "msg", 252)

		// Receiving msg #250 when recvCount == 0 skips indices 0..249 (250 keys == MAX_SKIP)
		val (bobAtLimit, dec250) = CryptoManager.ratchetDecrypt(bob, packets[250])
		assertEquals("msg-250", dec250)
		assertEquals(250, bobAtLimit.skippedKeys.size)

		// Skipped message #0 is still recoverable
		val (_, dec0) = CryptoManager.ratchetDecrypt(bobAtLimit, packets[0])
		assertEquals("msg-0", dec0)

		// Receiving msg #251 from fresh recvCount == 0 requires skipping 251 > MAX_SKIP -> rejected
		assertThrows(SecurityException::class.java) {
			CryptoManager.ratchetDecrypt(bob, packets[251])
		}
	}

	private fun prepareSkippedChainAcrossDhTurn(missedCount: Int): Pair<RatchetState, ByteArray> {
		var (alice, bob) = initRatchetPair()

		// Bob (needsDhRatchet = false) sends missedCount messages on B0 that Alice never receives (recvCount stays 0)
		val (bobAfterMissed, _) = encryptBatch(bob, "missed", missedCount)
		bob = bobAfterMissed

		// Alice sends one message (A1) so Bob marks needsDhRatchet = true
		val (aliceAfterSeed, aliceSeedPkt) = CryptoManager.ratchetEncrypt(alice, "seed")
		alice = aliceAfterSeed
		val (bobAfterSeed, _) = CryptoManager.ratchetDecrypt(bob, aliceSeedPkt)
		bob = bobAfterSeed

		// Bob rotates to B1, embedding prevChainLen = missedCount in the packet header
		val (_, bobNewTurnPkt) = CryptoManager.ratchetEncrypt(bob, "after-$missedCount-missed")
		val dhLen = ByteBuffer.wrap(bobNewTurnPkt).short.toInt() and 0xFFFF
		val headerPrevChainLen = ByteBuffer.wrap(bobNewTurnPkt, 2 + dhLen, 4).int
		assertEquals(missedCount, headerPrevChainLen)

		return alice to bobNewTurnPkt
	}

	@Test
	fun ratchet_maxSkipBoundary_acceptsAt250AndRejectsAt251AcrossDhTurn() {
		// Exactly 250 missed messages in previous DH chain -> accepted via prevChainLen skip
		val (aliceAtLimit, pktAtLimit) = prepareSkippedChainAcrossDhTurn(250)
		val (aliceAfter, decrypted) = CryptoManager.ratchetDecrypt(aliceAtLimit, pktAtLimit)
		assertEquals("after-250-missed", decrypted)
		assertEquals(250, aliceAfter.skippedKeys.size)

		// 251 missed messages in previous DH chain -> rejected via prevChainLen skip
		val (aliceAboveLimit, pktAboveLimit) = prepareSkippedChainAcrossDhTurn(251)
		assertThrows(SecurityException::class.java) {
			CryptoManager.ratchetDecrypt(aliceAboveLimit, pktAboveLimit)
		}
	}

	private fun encryptBatch(initialState: RatchetState, prefix: String, count: Int): Pair<RatchetState, List<ByteArray>> {
		var state = initialState
		val packets = ArrayList<ByteArray>(count)
		for (i in 0 until count) {
			val (nextState, pkt) = CryptoManager.ratchetEncrypt(state, "$prefix-$i")
			state = nextState
			packets.add(pkt)
		}
		return state to packets
	}

	@Test
	fun ratchet_skippedKeysCache_capsAt500EntriesAndEvictsOldest() {
		var (alice, bob) = initRatchetPair()

		// Turn 1: skip 250 messages (0..249)
		val (alice1, turn1Packets) = encryptBatch(alice, "t1", 251)
		alice = alice1
		val (bob1, decT1) = CryptoManager.ratchetDecrypt(bob, turn1Packets[250])
		assertEquals("t1-250", decT1)
		assertEquals(250, bob1.skippedKeys.size)

		// Bob replies so Alice performs a DH ratchet
		val (bob2, bReplyPkt) = CryptoManager.ratchetEncrypt(bob1, "turn-2")
		bob = bob2
		val (alice2, _) = CryptoManager.ratchetDecrypt(alice, bReplyPkt)
		alice = alice2

		// Turn 2: skip another 250 messages (total 500)
		val (alice3, turn2Packets) = encryptBatch(alice, "t2", 251)
		alice = alice3
		val (bob3, decT2) = CryptoManager.ratchetDecrypt(bob, turn2Packets[250])
		assertEquals("t2-250", decT2)
		assertEquals(500, bob3.skippedKeys.size)

		// Bob replies again so Alice starts Turn 3
		val (bob4, bReplyPkt2) = CryptoManager.ratchetEncrypt(bob3, "turn-3")
		bob = bob4
		val (alice4, _) = CryptoManager.ratchetDecrypt(alice, bReplyPkt2)
		alice = alice4

		// Turn 3: skip 2 messages -> cache stays capped at 500 and evicts oldest 2 (t1-0, t1-1)
		val (_, turn3Packets) = encryptBatch(alice, "t3", 3)
		val (bobCapped, decT3) = CryptoManager.ratchetDecrypt(bob, turn3Packets[2])
		assertEquals("t3-2", decT3)
		assertEquals(500, bobCapped.skippedKeys.size)

		// Newest skipped messages (Turn 3) and non-evicted Turn 1 entry (t1-2) decrypt; t1-0 and t1-1 were evicted
		val (bobAfterT3_0, decT3_0) = CryptoManager.ratchetDecrypt(bobCapped, turn3Packets[0])
		assertEquals("t3-0", decT3_0)
		val (bobAfterT3_1, decT3_1) = CryptoManager.ratchetDecrypt(bobAfterT3_0, turn3Packets[1])
		assertEquals("t3-1", decT3_1)
		val (_, decT1_2) = CryptoManager.ratchetDecrypt(bobAfterT3_1, turn1Packets[2])
		assertEquals("t1-2", decT1_2)

		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bobCapped, turn1Packets[0])
		}
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bobCapped, turn1Packets[1])
		}
	}

	@Test
	fun ratchet_aadMismatchAndTamperedPackets_areRejected() {
		var (alice, bob) = initRatchetPair()
		val aad = "msg-id-1:alice:bob".toByteArray(Charsets.UTF_8)
		val wrongAad = "msg-id-1:alice:mallory".toByteArray(Charsets.UTF_8)

		val (a1, pkt0) = CryptoManager.ratchetEncrypt(alice, "secret message", aad)
		val (_, pkt1) = CryptoManager.ratchetEncrypt(a1, "second secret", aad)

		// AAD mismatch
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, pkt0, wrongAad)
		}
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, pkt0, ByteArray(0))
		}

		// Tampered ciphertext / GCM auth tag
		val tamperedCiphertext = flipBit(pkt0, pkt0.lastIndex)
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, tamperedCiphertext, aad)
		}

		// Header structure: [2B dhLen][dhPub][4B prevChainLen][4B msgNum][12B IV][ciphertext+tag]
		val dhLen = ByteBuffer.wrap(pkt0).short.toInt() and 0xFFFF
		val ivOffset = 2 + dhLen + 4 + 4

		// Tampered IV
		val tamperedIv = flipBit(pkt0, ivOffset)
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, tamperedIv, aad)
		}

		// Tampered header prevChainLen (first establish dhrPublic with pkt0, or tamper pkt1's prevChainLen)
		val (bobAfter0, dec0) = CryptoManager.ratchetDecrypt(bob, pkt0, aad)
		assertEquals("secret message", dec0)
		bob = bobAfter0

		val tamperedPrevChainLen = flipBit(pkt1, 2 + dhLen + 3)
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, tamperedPrevChainLen, aad)
		}

		// Tampered header DH public key
		val tamperedDhPub = flipBit(pkt1, 2 + dhLen - 1)
		assertThrows(GeneralSecurityException::class.java) {
			CryptoManager.ratchetDecrypt(bob, tamperedDhPub, aad)
		}

		// Negative counter in header
		val negativeMsgNum = pkt1.copyOf().apply {
			ByteBuffer.wrap(this, 2 + dhLen + 4, 4).putInt(-1)
		}
		assertThrows(SecurityException::class.java) {
			CryptoManager.ratchetDecrypt(bob, negativeMsgNum, aad)
		}

		// Malformed / truncated packets
		assertThrows(IllegalArgumentException::class.java) {
			CryptoManager.ratchetDecrypt(bob, ByteArray(0), aad)
		}
		assertThrows(IllegalArgumentException::class.java) {
			CryptoManager.ratchetDecrypt(bob, ByteArray(1), aad)
		}
		assertThrows(IllegalArgumentException::class.java) {
			CryptoManager.ratchetDecrypt(bob, pkt1.copyOf(ivOffset + 5), aad)
		}
	}

	@Test
	fun ratchet_tamperedOutOfOrderPacket_doesNotConsumeSkippedKey() {
		val (alice0, bob0) = initRatchetPair()
		val (alice1, pkt0) = CryptoManager.ratchetEncrypt(alice0, "delayed-0")
		val (_, pkt1) = CryptoManager.ratchetEncrypt(alice1, "arrived-1")

		// Bob receives pkt1 first -> pkt0's key is stored in skippedKeys
		val (bobWithSkipped, dec1) = CryptoManager.ratchetDecrypt(bob0, pkt1)
		assertEquals("arrived-1", dec1)
		assertEquals(1, bobWithSkipped.skippedKeys.size)

		// Attacker sends corrupted pkt0 -> must fail without removing skipped key
		val corruptedPkt0 = flipBit(pkt0, pkt0.lastIndex)
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bobWithSkipped, corruptedPkt0)
		}
		assertEquals(1, bobWithSkipped.skippedKeys.size)

		// Genuine pkt0 still decrypts and then clears skippedKeys
		val (bobFinal, dec0) = CryptoManager.ratchetDecrypt(bobWithSkipped, pkt0)
		assertEquals("delayed-0", dec0)
		assertTrue(bobFinal.skippedKeys.isEmpty())
	}

	@Test
	fun ratchet_preservesInitializedFromReplyFlagAcrossEncryptAndDecrypt() {
		var (aliceReply, bobNormal) = initRatchetPair(
			initializedFromReplyA = true,
			initializedFromReplyB = false
		)
		assertTrue(aliceReply.initializedFromReply)
		assertFalse(bobNormal.initializedFromReply)

		// Encrypt with needsDhRatchet = true on Alice
		val (a1, p0) = CryptoManager.ratchetEncrypt(aliceReply, "m0")
		val (a2, p1) = CryptoManager.ratchetEncrypt(a1, "m1")
		aliceReply = a2
		assertTrue(aliceReply.initializedFromReply)

		// Decrypt out-of-order (skipping p0, triggering DH ratchet + skipMessageKeys)
		val (b1, dec1) = CryptoManager.ratchetDecrypt(bobNormal, p1)
		assertEquals("m1", dec1)
		assertFalse(b1.initializedFromReply)

		// Decrypt skipped message p0
		val (b2, dec0) = CryptoManager.ratchetDecrypt(b1, p0)
		assertEquals("m0", dec0)
		assertFalse(b2.initializedFromReply)

		// Bob replies; Alice decrypts across DH ratchet turn
		val (b3, replyPkt) = CryptoManager.ratchetEncrypt(b2, "reply")
		assertFalse(b3.initializedFromReply)
		val (a3, decReply) = CryptoManager.ratchetDecrypt(aliceReply, replyPkt)
		assertEquals("reply", decReply)
		assertTrue(a3.initializedFromReply)
	}

	@Test
	fun ratchet_wrongAadAndInOrderReplayAcrossEpochs_failWithoutMutatingState() {
		var (alice, bob) = initRatchetPair()
		val aad = "conv-1".toByteArray(Charsets.UTF_8)
		val wrongAad = "conv-2".toByteArray(Charsets.UTF_8)

		// Epoch 1: Alice sends a0 -> Bob receives a0
		val (a1, a0) = CryptoManager.ratchetEncrypt(alice, "epoch1-a0", aad)
		alice = a1
		val (b1, decA0) = CryptoManager.ratchetDecrypt(bob, a0, aad)
		bob = b1
		assertEquals("epoch1-a0", decA0)

		// Epoch 2: Bob replies b0 -> Alice sends a1 (missed/skipped) & a2 -> Bob receives a2 (creates skippedKey for a1)
		val (b2, b0) = CryptoManager.ratchetEncrypt(bob, "epoch2-b0", aad)
		bob = b2
		val (a2State, _) = CryptoManager.ratchetDecrypt(alice, b0, aad)
		val (a3State, a1Pkt) = CryptoManager.ratchetEncrypt(a2State, "epoch2-a1-missed", aad)
		val (a4State, a2Pkt) = CryptoManager.ratchetEncrypt(a3State, "epoch2-a2", aad)
		val (a5State, a3Pkt) = CryptoManager.ratchetEncrypt(a4State, "epoch2-a3-next", aad)
		alice = a5State

		val (b3, decA2) = CryptoManager.ratchetDecrypt(bob, a2Pkt, aad)
		bob = b3
		assertEquals("epoch2-a2", decA2)
		assertEquals(1, bob.skippedKeys.size)

		// Snapshot Bob's exact state (including skippedKeys map copy)
		val bobSnapshot = bob.copy(
			dhsPrivate = bob.dhsPrivate.copyOf(),
			dhsPublic = bob.dhsPublic.copyOf(),
			dhrPublic = bob.dhrPublic?.copyOf(),
			rootKey = bob.rootKey.copyOf(),
			sendChainKey = bob.sendChainKey?.copyOf(),
			recvChainKey = bob.recvChainKey?.copyOf(),
			skippedKeys = bob.skippedKeys.mapValuesTo(mutableMapOf()) { (_, v) -> v.copyOf() }
		)

		// Replaying prior-epoch a0, current-epoch a2, or passing wrong AAD on a3 must fail without mutating state
		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, a0, aad)
		}
		assertEquals(bobSnapshot, bob)

		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, a2Pkt, aad)
		}
		assertEquals(bobSnapshot, bob)

		assertThrows(AEADBadTagException::class.java) {
			CryptoManager.ratchetDecrypt(bob, a3Pkt, wrongAad)
		}
		assertEquals(bobSnapshot, bob)

		// Genuine skipped a1 and next valid a3 still decrypt cleanly
		val (b4, decA1) = CryptoManager.ratchetDecrypt(bob, a1Pkt, aad)
		assertEquals("epoch2-a1-missed", decA1)
		val (b5, decA3) = CryptoManager.ratchetDecrypt(b4, a3Pkt, aad)
		assertEquals("epoch2-a3-next", decA3)
		assertTrue(b5.skippedKeys.isEmpty())
	}
}

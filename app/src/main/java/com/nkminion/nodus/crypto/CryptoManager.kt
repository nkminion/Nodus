package com.nkminion.nodus.crypto

import android.util.Base64
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class RatchetState(
	val dhsPrivate: ByteArray,
	val dhsPublic: ByteArray,
	val dhrPublic: ByteArray?,
	val rootKey: ByteArray,
	val sendChainKey: ByteArray?,
	val recvChainKey: ByteArray?,
	val sendCount: Int = 0,
	val recvCount: Int = 0,
	val prevChainLen: Int = 0,
	val needsDhRatchet: Boolean = false,
	val skippedKeys: MutableMap<String, ByteArray> = mutableMapOf(),
	val initializedFromReply: Boolean = false
) {
	override fun equals(other: Any?): Boolean {
		if (this === other) return true
		if (javaClass != other?.javaClass) return false

		other as RatchetState

		if (sendCount != other.sendCount) return false
		if (recvCount != other.recvCount) return false
		if (prevChainLen != other.prevChainLen) return false
		if (needsDhRatchet != other.needsDhRatchet) return false
		if (initializedFromReply != other.initializedFromReply) return false
		if (!dhsPrivate.contentEquals(other.dhsPrivate)) return false
		if (!dhsPublic.contentEquals(other.dhsPublic)) return false
		if (!dhrPublic.contentEquals(other.dhrPublic)) return false
		if (!rootKey.contentEquals(other.rootKey)) return false
		if (!sendChainKey.contentEquals(other.sendChainKey)) return false
		if (!recvChainKey.contentEquals(other.recvChainKey)) return false
		if (skippedKeys.size != other.skippedKeys.size) return false
		if (!skippedKeys.all { (k, v) -> other.skippedKeys[k]?.contentEquals(v) == true }) return false

		return true
	}

	override fun hashCode(): Int {
		var result = sendCount
		result = 31 * result + recvCount
		result = 31 * result + prevChainLen
		result = 31 * result + needsDhRatchet.hashCode()
		result = 31 * result + initializedFromReply.hashCode()
		result = 31 * result + dhsPrivate.contentHashCode()
		result = 31 * result + dhsPublic.contentHashCode()
		result = 31 * result + (dhrPublic?.contentHashCode() ?: 0)
		result = 31 * result + rootKey.contentHashCode()
		result = 31 * result + (sendChainKey?.contentHashCode() ?: 0)
		result = 31 * result + (recvChainKey?.contentHashCode() ?: 0)
		val skippedHash = skippedKeys.entries.sumOf { (k, v) -> k.hashCode() xor v.contentHashCode() }
		result = 31 * result + skippedHash
		return result
	}
}

object CryptoManager
{
	private const val MAX_SKIP = 250
	private const val MAX_SKIPPED_KEYS = 500
	const val CHAR_LIMIT = 256
	private fun compareByteArrays(a: ByteArray, b: ByteArray): Int
	{
		val minLen = minOf(a.size, b.size)
		for (i in 0 until minLen) {
			val aByte = a[i].toInt() and 0xFF
			val bByte = b[i].toInt() and 0xFF
			if (aByte != bByte) return aByte - bByte
		}
		return a.size - b.size
	}

	fun verifySignature(
		publicKeyBytes: ByteArray,
		data: ByteArray,
		signatureBytes: ByteArray
	): Boolean
	{
		return try {
			val keyFactory = KeyFactory.getInstance("EC")
			val publicKey = keyFactory.generatePublic(X509EncodedKeySpec(publicKeyBytes))

			val signature = Signature.getInstance("SHA256withECDSA")
			signature.initVerify(publicKey)
			signature.update(data)
			signature.verify(signatureBytes)
		}
		catch (_: Exception)
		{
			false
		}
	}

	fun generateEcKeyPair(): KeyPair
	{
		val keyPairGen = KeyPairGenerator.getInstance("EC")
		keyPairGen.initialize(256)
		return keyPairGen.generateKeyPair()
	}

	fun deriveSharedSecret(myPrivateKey: java.security.PrivateKey, peerPublicKeyBytes: ByteArray): ByteArray
	{
		val keyFactory = KeyFactory.getInstance("EC")
		val peerPublicKey = keyFactory.generatePublic(X509EncodedKeySpec(peerPublicKeyBytes))

		val keyAgreement = KeyAgreement.getInstance("ECDH")
		keyAgreement.init(myPrivateKey)
		keyAgreement.doPhase(peerPublicKey, true)
		val rawSecret = keyAgreement.generateSecret()

		val sha256 = MessageDigest.getInstance("SHA-256")
		return sha256.digest(rawSecret)
	}

	private fun deriveSharedSecretFromBytes(myPrivateKeyBytes: ByteArray, peerPublicKeyBytes: ByteArray): ByteArray
	{
		val keyFactory = KeyFactory.getInstance("EC")
		val privateKey = keyFactory.generatePrivate(PKCS8EncodedKeySpec(myPrivateKeyBytes))
		return deriveSharedSecret(privateKey, peerPublicKeyBytes)
	}

	fun generateSasCode(
		myPubKey: ByteArray,
		peerPubKey: ByteArray,
		myIdentityPub: ByteArray,
		peerIdentityPub: ByteArray,
		sharedSecret: ByteArray
	): String
	{
		val digest = MessageDigest.getInstance("SHA-256")
		val myMaterial = myPubKey + myIdentityPub
		val peerMaterial = peerPubKey + peerIdentityPub

		val compareResult = compareByteArrays(myMaterial, peerMaterial)
		if (compareResult <= 0) {
			digest.update(myMaterial)
			digest.update(peerMaterial)
		} else {
			digest.update(peerMaterial)
			digest.update(myMaterial)
		}
		digest.update(sharedSecret)

		val hash = digest.digest()
		val codeInt = ((hash[0].toInt() and 0xFF) shl 24) or
				((hash[1].toInt() and 0xFF) shl 16) or
				((hash[2].toInt() and 0xFF) shl 8) or
				(hash[3].toInt() and 0xFF)

		val positiveCode = (codeInt.toLong() and 0xFFFFFFFFL) % 1_000_000L
		return String.format(Locale.US,"%06d", positiveCode)
	}

	fun hkdfSha256(salt: ByteArray, ikm: ByteArray, info: ByteArray, length: Int = 64): ByteArray
	{
		val mac = Mac.getInstance("HmacSHA256")
		val actualSalt = if (salt.isEmpty()) ByteArray(32) else salt
		mac.init(SecretKeySpec(actualSalt, "HmacSHA256"))
		val prk = mac.doFinal(ikm)

		val okm = ByteArray(length)
		var t = ByteArray(0)
		var offset = 0
		var counter: Byte = 1

		while (offset < length)
		{
			mac.init(SecretKeySpec(prk, "HmacSHA256"))
			mac.update(t)
			mac.update(info)
			mac.update(counter)
			t = mac.doFinal()

			val toCopy = minOf(t.size, length - offset)
			System.arraycopy(t, 0, okm, offset, toCopy)
			offset += toCopy
			counter++
		}
		return okm
	}

	fun computeSessionMac(sessionKey: ByteArray, data: ByteArray): ByteArray
	{
		val authKey = hkdfSha256(ByteArray(32), sessionKey, "NodusIdentityAuth".toByteArray(), 32)
		val mac = Mac.getInstance("HmacSHA256")
		mac.init(SecretKeySpec(authKey, "HmacSHA256"))
		return mac.doFinal(data)
	}

	fun verifySessionMac(sessionKey: ByteArray, data: ByteArray, expectedMac: ByteArray): Boolean
	{
		val actualMac = computeSessionMac(sessionKey, data)
		return MessageDigest.isEqual(actualMac, expectedMac)
	}
	private fun kdfRk(rootKey: ByteArray, dhOut: ByteArray): Pair<ByteArray, ByteArray>
    {
		val derived = hkdfSha256(rootKey, dhOut, "NodusRatchetRK".toByteArray(), 64)
		return derived.copyOfRange(0, 32) to derived.copyOfRange(32, 64)
	}

	private fun kdfCk(chainKey: ByteArray): Pair<ByteArray, ByteArray>
    {
		val mac = Mac.getInstance("HmacSHA256")
		mac.init(SecretKeySpec(chainKey, "HmacSHA256"))
		val nextCk = mac.doFinal(byteArrayOf(0x01))

		mac.init(SecretKeySpec(chainKey, "HmacSHA256"))
		val msgKey = mac.doFinal(byteArrayOf(0x02))
		return nextCk to msgKey
	}

	fun initRatchetSymmetric(
		sharedSecret: ByteArray,
		myInitialEcdhKeyPair: KeyPair,
		peerInitialEcdhPub: ByteArray,
		isLexicographicallySmaller: Boolean,
		initializedFromReply: Boolean = false
	): RatchetState
	{
		val derived = hkdfSha256(ByteArray(32), sharedSecret, "NodusRatchetInit".toByteArray(), 96)
		val rk = derived.copyOfRange(0, 32)
		val chainSmallToLarge = derived.copyOfRange(32, 64)
		val chainLargeToSmall = derived.copyOfRange(64, 96)

		return RatchetState(
			dhsPrivate = myInitialEcdhKeyPair.private.encoded,
			dhsPublic = myInitialEcdhKeyPair.public.encoded,
			dhrPublic = peerInitialEcdhPub,
			rootKey = rk,
			sendChainKey = if (isLexicographicallySmaller) chainSmallToLarge else chainLargeToSmall,
			recvChainKey = if (isLexicographicallySmaller) chainLargeToSmall else chainSmallToLarge,
			needsDhRatchet = isLexicographicallySmaller,
			initializedFromReply = initializedFromReply
		)
	}

	fun ratchetEncrypt(
		state: RatchetState,
		plaintext: String,
		associatedData: ByteArray = ByteArray(0)
	): Pair<RatchetState, ByteArray>
    {
		var workingState = state
		if (workingState.needsDhRatchet && workingState.dhrPublic != null)
		{
			val newDhs = generateEcKeyPair()
			val dhSend = deriveSharedSecret(newDhs.private, workingState.dhrPublic)
			val (rk, cks) = kdfRk(workingState.rootKey, dhSend)
			workingState = workingState.copy(
				dhsPrivate = newDhs.private.encoded,
				dhsPublic = newDhs.public.encoded,
				rootKey = rk,
				sendChainKey = cks,
				prevChainLen = workingState.sendCount,
				sendCount = 0,
				needsDhRatchet = false
			)
		}

		val currentCks = workingState.sendChainKey ?: throw IllegalStateException("Send chain not initialized")
		val (nextCks, msgKey) = kdfCk(currentCks)
		val plaintextBytes = plaintext.take(CHAR_LIMIT).toByteArray(Charsets.UTF_8)

		val dhPub = workingState.dhsPublic
		val headerBytes = ByteBuffer.allocate(2 + dhPub.size + 4 + 4).apply {
			putShort(dhPub.size.toShort())
			put(dhPub)
			putInt(workingState.prevChainLen)
			putInt(workingState.sendCount)
		}.array()

		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(msgKey, "AES"))
		cipher.updateAAD(headerBytes + associatedData)
		val iv = cipher.iv
		val ciphertext = cipher.doFinal(plaintextBytes)

		val buffer = ByteBuffer.allocate(headerBytes.size + iv.size + ciphertext.size)
		buffer.put(headerBytes)
		buffer.put(iv)
		buffer.put(ciphertext)

		return workingState.copy(sendChainKey = nextCks, sendCount = workingState.sendCount + 1) to buffer.array()
	}

	fun ratchetDecrypt(
		state: RatchetState,
		packetBytes: ByteArray,
		associatedData: ByteArray = ByteArray(0)
	): Pair<RatchetState, String>
    {
		if (packetBytes.size < 2) throw IllegalArgumentException("Packet too short")
		val buffer = ByteBuffer.wrap(packetBytes)
		val dhLen = buffer.short.toInt() and 0xFFFF
		if (buffer.remaining() < dhLen + 4 + 4 + 12) throw IllegalArgumentException("Malformed ratchet packet")
		val headerDhPub = ByteArray(dhLen).also { buffer.get(it) }
		val prevChainLen = buffer.int
		val msgNum = buffer.int
		if (prevChainLen < 0 || msgNum < 0) throw SecurityException("Invalid ratchet counter")
		val headerBytes = packetBytes.copyOfRange(0, 2 + dhLen + 4 + 4)
		val aad = headerBytes + associatedData
		val iv = ByteArray(12).also { buffer.get(it) }
		val ciphertext = ByteArray(buffer.remaining()).also { buffer.get(it) }

		var workingState = state
		val skippedId = "${Base64.encodeToString(headerDhPub, Base64.NO_WRAP)}:$msgNum"

		workingState.skippedKeys[skippedId]?.let { skippedMk ->
			val plaintext = decryptWithKey(skippedMk, iv, ciphertext, aad)
			val updatedSkipped = workingState.skippedKeys.toMutableMap().apply { remove(skippedId) }
			return workingState.copy(skippedKeys = updatedSkipped) to plaintext
		}

		if (workingState.dhrPublic == null || !workingState.dhrPublic.contentEquals(headerDhPub))
		{
			workingState = skipMessageKeys(workingState, prevChainLen)
			workingState = dhRatchetStep(workingState, headerDhPub)
		}

		workingState = skipMessageKeys(workingState, msgNum)
		val currentCkr = workingState.recvChainKey ?: throw IllegalStateException("Receive chain not initialized")
		val (nextCkr, msgKey) = kdfCk(currentCkr)
		val plaintext = decryptWithKey(msgKey, iv, ciphertext, aad)

		return workingState.copy(recvChainKey = nextCkr, recvCount = workingState.recvCount + 1) to plaintext
	}

	private fun skipMessageKeys(state: RatchetState, until: Int): RatchetState
	{
		var ckr = state.recvChainKey ?: return state
		var nr = state.recvCount
		if (until - nr > MAX_SKIP) throw SecurityException("Too many skipped messages")
		val dhr = state.dhrPublic ?: return state
		val dhrB64 = Base64.encodeToString(dhr, Base64.NO_WRAP)
		val newSkipped = state.skippedKeys.toMutableMap()

		while (nr < until)
		{
			val (nextCk, mk) = kdfCk(ckr)
			newSkipped["$dhrB64:$nr"] = mk
			if (newSkipped.size > MAX_SKIPPED_KEYS)
			{
				newSkipped.keys.firstOrNull()?.let { newSkipped.remove(it) }
			}
			ckr = nextCk
			nr++
		}
		return state.copy(recvChainKey = ckr, recvCount = nr, skippedKeys = newSkipped)
	}

	private fun dhRatchetStep(state: RatchetState, peerNewDhPub: ByteArray): RatchetState
	{
		val dhRecv = deriveSharedSecretFromBytes(state.dhsPrivate, peerNewDhPub)
		val (rk1, ckr) = kdfRk(state.rootKey, dhRecv)

		return state.copy(
			dhrPublic = peerNewDhPub,
			rootKey = rk1,
			recvChainKey = ckr,
			recvCount = 0,
			needsDhRatchet = true
		)
	}

	private fun decryptWithKey(msgKey: ByteArray, iv: ByteArray, ciphertext: ByteArray, aad: ByteArray): String
	{
		val cipher = Cipher.getInstance("AES/GCM/NoPadding")
		cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(msgKey, "AES"), GCMParameterSpec(128, iv))
		cipher.updateAAD(aad)
		return String(cipher.doFinal(ciphertext), Charsets.UTF_8)
	}
}
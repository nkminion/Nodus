package com.nkminion.nodus.service

import com.google.android.gms.nearby.connection.ConnectionInfo
import com.nkminion.nodus.crypto.CryptoManager
import com.nkminion.nodus.data.PayloadType
import java.nio.ByteBuffer
import java.security.KeyPair
import java.security.Signature
import java.util.UUID

internal object TestPacketBuilders {

	fun signWithKeyPair(keyPair: KeyPair, data: ByteArray): ByteArray {
		val signature = Signature.getInstance("SHA256withECDSA")
		signature.initSign(keyPair.private)
		signature.update(data)
		return signature.sign()
	}

	fun buildFloodEnvelope(packetId: Long, ttl: Byte, innerPayload: ByteArray): ByteArray =
		ByteBuffer.allocate(1 + 8 + 1 + innerPayload.size).apply {
			put(PayloadType.FloodEnvelope.code)
			putLong(packetId)
			put(ttl)
			put(innerPayload)
		}.array()

	fun buildSignedKeyExchange(
		senderUuid: String,
		targetUuid: String,
		signerKeyPair: KeyPair,
		isReply: Boolean,
		ephPubBytes: ByteArray,
		advertisedIdPubBytes: ByteArray = signerKeyPair.public.encoded
	): ByteArray {
		val replyByte: Byte = if (isReply) 1 else 0
		val signedData = "NODUS_KEX_V1:$senderUuid:$targetUuid:".toByteArray(Charsets.UTF_8) +
			byteArrayOf(replyByte) + ephPubBytes
		val sig = signWithKeyPair(signerKeyPair, signedData)
		return ByteBuffer.allocate(1 + 1 + 2 + ephPubBytes.size + 2 + advertisedIdPubBytes.size + 2 + sig.size).apply {
			put(PayloadType.KeyExchange.code)
			put(replyByte)
			putShort(ephPubBytes.size.toShort())
			put(ephPubBytes)
			putShort(advertisedIdPubBytes.size.toShort())
			put(advertisedIdPubBytes)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
	}

	fun buildIdentityAnnounce(
		sessionKey: ByteArray,
		identityPubBytes: ByteArray,
		displayName: String
	): ByteArray {
		val nameBytes = displayName.toByteArray(Charsets.UTF_8)
		val body = ByteBuffer.allocate(2 + identityPubBytes.size + 2 + nameBytes.size).apply {
			putShort(identityPubBytes.size.toShort())
			put(identityPubBytes)
			putShort(nameBytes.size.toShort())
			put(nameBytes)
		}.array()
		val mac = CryptoManager.computeSessionMac(sessionKey, body)
		return byteArrayOf(PayloadType.IdentityAnnounce.code) + body + mac
	}

	fun buildSignedVerifyResponse(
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

	fun buildSignedPresenceBeacon(
		senderUuid: String,
		displayName: String,
		timestamp: Long,
		signerKeyStore: InMemoryKeyStore? = null
	): ByteArray {
		val uuidBytes = senderUuid.toByteArray(Charsets.UTF_8)
		val nameBytes = displayName.toByteArray(Charsets.UTF_8)
		val sig = signerKeyStore?.signData("$senderUuid:$displayName:$timestamp".toByteArray(Charsets.UTF_8))
			?: ByteArray(64) { 0x11 }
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

	fun buildSignedMutualVerifyRequest(
		requesterUuid: String,
		targetUuid: String,
		timestamp: Long,
		signerKeyStore: InMemoryKeyStore
	): ByteArray {
		val sig = signerKeyStore.signData(
			"NODUS_MVR_V1:$requesterUuid:$targetUuid:$timestamp".toByteArray(Charsets.UTF_8)
		)
		val reqBytes = requesterUuid.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		return ByteBuffer.allocate(1 + 8 + 2 + reqBytes.size + 2 + targetBytes.size + 2 + sig.size).apply {
			put(PayloadType.MutualVerifyRequest.code)
			putLong(timestamp)
			putShort(reqBytes.size.toShort())
			put(reqBytes)
			putShort(targetBytes.size.toShort())
			put(targetBytes)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
	}

	fun buildSignedMutualVerifyResponse(
		requesterUuid: String,
		bridgeUuid: String,
		targetUuid: String,
		targetPubKeyBase64: String,
		timestamp: Long,
		bridgeSigner: InMemoryKeyStore
	): ByteArray {
		val attestation = "NODUS_MV_V1:$requesterUuid:$bridgeUuid:$targetUuid:$targetPubKeyBase64:$timestamp"
			.toByteArray(Charsets.UTF_8)
		val sig = bridgeSigner.signData(attestation)
		val reqBytes = requesterUuid.toByteArray(Charsets.UTF_8)
		val bridgeBytes = bridgeUuid.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		val pubKeyBytes = targetPubKeyBase64.toByteArray(Charsets.UTF_8)
		return ByteBuffer.allocate(
			1 + 8 + 2 + reqBytes.size + 2 + bridgeBytes.size + 2 + targetBytes.size + 2 + pubKeyBytes.size + sig.size
		).apply {
			put(PayloadType.MutualVerifyResponse.code)
			putLong(timestamp)
			putShort(reqBytes.size.toShort())
			put(reqBytes)
			putShort(bridgeBytes.size.toShort())
			put(bridgeBytes)
			putShort(targetBytes.size.toShort())
			put(targetBytes)
			putShort(pubKeyBytes.size.toShort())
			put(pubKeyBytes)
			put(sig)
		}.array()
	}

	fun buildSignedMultiHopKeyExchange(
		sender: MeshNode,
		targetUuid: String,
		isReply: Boolean,
		timestamp: Long,
		ephPubBytes: ByteArray,
		displayName: String = sender.label
	): ByteArray {
		val replyByte: Byte = if (isReply) 1 else 0
		val nameBytes = displayName.toByteArray(Charsets.UTF_8)
		val ephAndName = ByteBuffer.allocate(2 + ephPubBytes.size + 2 + nameBytes.size).apply {
			putShort(ephPubBytes.size.toShort())
			put(ephPubBytes)
			putShort(nameBytes.size.toShort())
			put(nameBytes)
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

	fun buildChatMessagePacket(
		msgUuid: UUID,
		senderUuid: String,
		targetUuid: String,
		ratchetCiphertext: ByteArray
	): ByteArray {
		val senderBytes = senderUuid.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		return ByteBuffer.allocate(1 + 16 + 2 + senderBytes.size + 2 + targetBytes.size + ratchetCiphertext.size).apply {
			put(PayloadType.ChatMessage.code)
			putLong(msgUuid.mostSignificantBits)
			putLong(msgUuid.leastSignificantBits)
			putShort(senderBytes.size.toShort())
			put(senderBytes)
			putShort(targetBytes.size.toShort())
			put(targetBytes)
			put(ratchetCiphertext)
		}.array()
	}

	fun buildSignedChatAck(
		msgUuid: UUID,
		senderUuid: String,
		targetUuid: String,
		signerKeyStore: InMemoryKeyStore
	): ByteArray {
		val sig = signerKeyStore.signData("$msgUuid:$senderUuid:$targetUuid".toByteArray(Charsets.UTF_8))
		val senderBytes = senderUuid.toByteArray(Charsets.UTF_8)
		val targetBytes = targetUuid.toByteArray(Charsets.UTF_8)
		return ByteBuffer.allocate(1 + 16 + 2 + senderBytes.size + 2 + targetBytes.size + 2 + sig.size).apply {
			put(PayloadType.ChatAck.code)
			putLong(msgUuid.mostSignificantBits)
			putLong(msgUuid.leastSignificantBits)
			putShort(senderBytes.size.toShort())
			put(senderBytes)
			putShort(targetBytes.size.toShort())
			put(targetBytes)
			putShort(sig.size.toShort())
			put(sig)
		}.array()
	}
}

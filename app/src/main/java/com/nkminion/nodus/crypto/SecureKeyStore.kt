package com.nkminion.nodus.crypto

import android.annotation.SuppressLint
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.GeneralSecurityException
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.ProviderException
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface KeyStoreProvider
{
	fun getMyIdentityPublicKeyBytes(): ByteArray
	fun signData(data: ByteArray): ByteArray
	fun storeRatchetState(peerUuid: String, state: RatchetState): Boolean
	fun getRatchetState(peerUuid: String): RatchetState?
}

class SecureKeyStore(context: Context) : KeyStoreProvider
{
	private val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
	private val masterKeyAlias = "NodusMasterKey"
	private val identityKeyAlias = "NodusIdentitySigningKey"
	private val prefs = context.getSharedPreferences("NodusKeysVault", Context.MODE_PRIVATE)

	init
	{
		try
		{
			ensureMasterKeyExists()
			ensureIdentityKeyExists()
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Keystore init failed: ${e.message}")
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Keystore HAL error during init: ${e.message}")
		}
	}

	private fun ensureMasterKeyExists()
	{
		if (!keyStore.containsAlias(masterKeyAlias))
		{
			val keyGen = KeyGenerator.getInstance(
				KeyProperties.KEY_ALGORITHM_AES,
				"AndroidKeyStore"
			)
			val spec = KeyGenParameterSpec.Builder(
				masterKeyAlias,
				KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
			)
			.setBlockModes(KeyProperties.BLOCK_MODE_GCM)
			.setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
			.setKeySize(256)
			.build()

			keyGen.init(spec)
			keyGen.generateKey()
		}
	}

	private fun ensureIdentityKeyExists()
	{
		if (!keyStore.containsAlias(identityKeyAlias))
		{
			val keyPairGen = KeyPairGenerator.getInstance(
				KeyProperties.KEY_ALGORITHM_EC,
				"AndroidKeyStore"
			)
			val spec = KeyGenParameterSpec.Builder(
				identityKeyAlias,
				KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
			)
				.setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
				.setDigests(KeyProperties.DIGEST_SHA256)
				.build()

			keyPairGen.initialize(spec)
			keyPairGen.generateKeyPair()
		}
	}

	private fun getMasterKey(): SecretKey?
	{
		return try
		{
			ensureMasterKeyExists()
			keyStore.getKey(masterKeyAlias, null) as? SecretKey
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Failed to load master key: ${e.message}")
			null
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Keystore HAL error loading master key: ${e.message}")
			null
		}
	}

	override fun getMyIdentityPublicKeyBytes(): ByteArray
	{
		return try
		{
			ensureIdentityKeyExists()
			keyStore.getCertificate(identityKeyAlias)?.publicKey?.encoded ?: ByteArray(0)
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Failed to load identity public key: ${e.message}")
			ByteArray(0)
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Keystore HAL error loading identity key: ${e.message}")
			ByteArray(0)
		}
	}

	override fun signData(data: ByteArray): ByteArray
	{
		return try
		{
			ensureIdentityKeyExists()
			val privateKey = keyStore.getKey(identityKeyAlias, null) as? PrivateKey ?: return ByteArray(0)
			val signature = Signature.getInstance("SHA256withECDSA")
			signature.initSign(privateKey)
			signature.update(data)
			signature.sign()
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Failed to sign data: ${e.message}")
			ByteArray(0)
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Keystore HAL error signing data: ${e.message}")
			ByteArray(0)
		}
	}

	override fun storeRatchetState(peerUuid: String, state: RatchetState): Boolean
	{
		val json = JSONObject().apply {
			put("dhsPriv", Base64.encodeToString(state.dhsPrivate, Base64.NO_WRAP))
			put("dhsPub", Base64.encodeToString(state.dhsPublic, Base64.NO_WRAP))
			put("dhrPub", state.dhrPublic?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
			put("rk", Base64.encodeToString(state.rootKey, Base64.NO_WRAP))
			put("cks", state.sendChainKey?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
			put("ckr", state.recvChainKey?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: JSONObject.NULL)
			put("ns", state.sendCount)
			put("nr", state.recvCount)
			put("pn", state.prevChainLen)
			put("needsDhRatchet", state.needsDhRatchet)
			put("fromReply", state.initializedFromReply)
			val skippedJson = JSONObject()
			state.skippedKeys.forEach { (k, v) -> skippedJson.put(k, Base64.encodeToString(v, Base64.NO_WRAP)) }
			put("skipped", skippedJson)
		}
		return encryptAndSave("ratchet_$peerUuid", json.toString().toByteArray(Charsets.UTF_8))
	}

	override fun getRatchetState(peerUuid: String): RatchetState?
    {
		val raw = loadAndDecrypt("ratchet_$peerUuid") ?: return null
		return try
		{
			val json = JSONObject(String(raw, Charsets.UTF_8))
			val skippedJson = json.optJSONObject("skipped") ?: JSONObject()
			val skippedMap = mutableMapOf<String, ByteArray>()
			skippedJson.keys().forEach { key -> skippedMap[key] = Base64.decode(skippedJson.getString(key), Base64.NO_WRAP) }

			RatchetState(
				dhsPrivate = Base64.decode(json.getString("dhsPriv"), Base64.NO_WRAP),
				dhsPublic = Base64.decode(json.getString("dhsPub"), Base64.NO_WRAP),
				dhrPublic = if (json.isNull("dhrPub")) null else Base64.decode(json.getString("dhrPub"), Base64.NO_WRAP),
				rootKey = Base64.decode(json.getString("rk"), Base64.NO_WRAP),
				sendChainKey = if (json.isNull("cks")) null else Base64.decode(json.getString("cks"), Base64.NO_WRAP),
				recvChainKey = if (json.isNull("ckr")) null else Base64.decode(json.getString("ckr"), Base64.NO_WRAP),
				sendCount = json.getInt("ns"),
				recvCount = json.getInt("nr"),
				prevChainLen = json.getInt("pn"),
				needsDhRatchet = json.optBoolean("needsDhRatchet", false),
				skippedKeys = skippedMap,
				initializedFromReply = json.optBoolean("fromReply", false)
			)
		}
		catch (e: Exception)
		{
			Log.e("SecureKeyStore", "Corrupted ratchet state for $peerUuid: ${e.message}")
			null
		}
	}

	@SuppressLint("ApplySharedPref")
	private fun encryptAndSave(prefKey: String, data: ByteArray): Boolean
	{
		val masterKey = getMasterKey() ?: return false
		return try
		{
			val cipher = Cipher.getInstance("AES/GCM/NoPadding")
			cipher.init(Cipher.ENCRYPT_MODE, masterKey)

			val iv = cipher.iv
			val encryptedBytes = cipher.doFinal(data)
			val payload = Base64.encodeToString(iv, Base64.NO_WRAP) + ":" +
			Base64.encodeToString(encryptedBytes, Base64.NO_WRAP)

			prefs.edit().putString(prefKey, payload).commit()
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Failed to encrypt $prefKey: ${e.message}")
			false
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Keystore HAL error encrypting $prefKey: ${e.message}")
			false
		}
	}

	private fun loadAndDecrypt(prefKey: String): ByteArray?
	{
		val payload = prefs.getString(prefKey, null) ?: return null
		val parts = payload.split(":")
		if (parts.size != 2) return null

		return try
		{
			val iv = Base64.decode(parts[0], Base64.NO_WRAP)
			val encryptedBytes = Base64.decode(parts[1], Base64.NO_WRAP)

			val cipher = Cipher.getInstance("AES/GCM/NoPadding")
			val masterKey = getMasterKey() ?: return null
			cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, iv))

			cipher.doFinal(encryptedBytes)
		}
		catch (e: GeneralSecurityException)
		{
			Log.e("SecureKeyStore", "Failed to decrypt $prefKey: ${e.message}")
			null
		}
		catch (e: IllegalArgumentException)
		{
			Log.e("SecureKeyStore", "Corrupted payload for $prefKey: ${e.message}")
			null
		}
		catch (e: ProviderException)
		{
			Log.e("SecureKeyStore", "Android Keystore unavailable for $prefKey: ${e.message}")
			null
		}
	}
}
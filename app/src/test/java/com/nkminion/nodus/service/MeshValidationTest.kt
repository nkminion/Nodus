package com.nkminion.nodus.service

import android.Manifest
import android.os.Build
import com.nkminion.nodus.data.PayloadType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID

class MeshValidationTest {

	// --- isCanonicalUuid ---

	@Test
	fun isCanonicalUuid_acceptsValidLowercaseRfc4122Uuids() {
		assertTrue(MeshService.isCanonicalUuid("550e8400-e29b-41d4-a716-446655440000"))
		assertTrue(MeshService.isCanonicalUuid("00000000-0000-0000-0000-000000000000"))
		assertTrue(MeshService.isCanonicalUuid("ffffffff-ffff-ffff-ffff-ffffffffffff"))
		repeat(10) {
			assertTrue(MeshService.isCanonicalUuid(UUID.randomUUID().toString()))
		}
	}

	@Test
	fun isCanonicalUuid_rejectsUppercaseShortFormsWhitespaceEmptyAndMalformed() {
		val invalidInputs = listOf(
			"",
			" ",
			"\t\n",
			"550E8400-E29B-41D4-A716-446655440000",
			"550e8400-e29b-41d4-a716-44665544000A",
			"1-2-3-4-5",
			"550e8400-e29b-41d4-a716-44665544000",
			"550e8400-e29b-41d4-a716-4466554400000",
			"550e8400e29b41d4a716446655440000",
			" 550e8400-e29b-41d4-a716-446655440000",
			"550e8400-e29b-41d4-a716-446655440000 ",
			"550e8400-e29b-41d4-a716-446655440000\n",
			"550e8400-e29b-41d4-a716-4466 5440000",
			"550e8400-e29b-41d4-a716-44665544000g",
			"550e8400_e29b_41d4_a716_446655440000"
		)

		for (candidate in invalidInputs) {
			assertFalse("Expected '$candidate' to be rejected", MeshService.isCanonicalUuid(candidate))
		}
	}

	// --- sanitizeDisplayName ---

	@Test
	fun sanitizeDisplayName_stripsAsciiControlsC1ControlsBidiAndLineSeparators() {
		assertEquals("Alice", MeshService.sanitizeDisplayName("Al\nice\r\t\u0000\u001F\u007F"))
		assertEquals("Node1", MeshService.sanitizeDisplayName("Node\u0080\u0085\u009B\u009F1"))
		assertEquals("Bob", MeshService.sanitizeDisplayName("\u202EBob\u202C"))
		assertEquals("Carol", MeshService.sanitizeDisplayName("\u2066Ca\u200Brol\uFEFF\u2069"))
		assertEquals("abc", MeshService.sanitizeDisplayName("a\u2028b\u2029c"))
	}

	@Test
	fun sanitizeDisplayName_trimsWhitespaceAroundAndExposedByTruncation() {
		assertEquals("Nodus User", MeshService.sanitizeDisplayName("   Nodus User   "))
		assertEquals("Nodus", MeshService.sanitizeDisplayName("\n\t  Nodus \u202E  \r"))

		// 63 chars + space + trailing text -> truncated at 64 leaves trailing space, which is trimmed to 63
		val inputWithSpaceAt63 = "a".repeat(63) + " zzz"
		assertEquals("a".repeat(63), MeshService.sanitizeDisplayName(inputWithSpaceAt63))
	}

	@Test
	fun sanitizeDisplayName_returnsNullForBlankOrControlOnlyStrings() {
		val emptyOrControlOnly = listOf(
			"",
			"   ",
			"\n\r\t",
			"\u0000\u001F\u007F",
			"\u0085\u009B",
			"\u202E\u202C\u200B\uFEFF\u2028\u2029",
			" \u202E \t \n \u0085 "
		)

		for (raw in emptyOrControlOnly) {
			assertNull("Expected null for '$raw'", MeshService.sanitizeDisplayName(raw))
		}
	}

	@Test
	fun sanitizeDisplayName_truncatesAt64Utf16CharsWithoutSplittingSurrogatePair() {
		val exact64 = "n".repeat(64)
		assertEquals(exact64, MeshService.sanitizeDisplayName(exact64))

		val overLimitAscii = "a".repeat(64) + "bcde"
		val sanitizedOverLimit = MeshService.sanitizeDisplayName(overLimitAscii)
		assertEquals("a".repeat(64), sanitizedOverLimit)
		assertEquals(64, sanitizedOverLimit?.length)

		// Emoji "😀" is U+1F600 -> UTF-16 surrogate pair (\uD83D\uDE00, length 2)
		val emoji = "\uD83D\uDE00"
		assertEquals(2, emoji.length)

		// Emoji spans index 63..64 (high surrogate at index 63, low surrogate at index 64)
		val boundarySplitInput = "a".repeat(63) + emoji
		assertEquals(65, boundarySplitInput.length)
		val boundaryResult = MeshService.sanitizeDisplayName(boundarySplitInput)
		assertEquals("a".repeat(63), boundaryResult)
		assertEquals(63, boundaryResult?.length)
		assertFalse(Character.isHighSurrogate(boundaryResult!!.last()))

		// Emoji completely inside limit at index 62..63 (length 64) must remain intact
		val fitsInsideLimit = "a".repeat(62) + emoji + "tail"
		val fitsResult = MeshService.sanitizeDisplayName(fitsInsideLimit)
		assertEquals("a".repeat(62) + emoji, fitsResult)
		assertEquals(64, fitsResult?.length)

		// Dropping trailing split surrogate exposes preceding space -> also trimmed
		val spaceBeforeSplitEmoji = "a".repeat(62) + " " + emoji
		assertEquals("a".repeat(62), MeshService.sanitizeDisplayName(spaceBeforeSplitEmoji))
	}

	@Test
	fun payloadType_fromByte_roundTripsKnownEntriesAndReturnsNullForUnknown() {
		for (type in PayloadType.entries) {
			assertEquals(type, PayloadType.fromByte(type.code))
		}
		assertNull(PayloadType.fromByte(0x00))
		assertNull(PayloadType.fromByte(0x7F))
		assertNull(PayloadType.fromByte((-1).toByte()))
	}

	@Test
	fun requiredNearbyPermissions_gatesAccessLocalNetworkStrictlyToApi37Plus() {
		val api31 = MeshService.requiredNearbyPermissions(Build.VERSION_CODES.S)
		assertEquals(
			listOf(
				Manifest.permission.BLUETOOTH_ADVERTISE,
				Manifest.permission.BLUETOOTH_CONNECT,
				Manifest.permission.BLUETOOTH_SCAN,
				Manifest.permission.ACCESS_FINE_LOCATION
			),
			api31
		)

		val api36 = MeshService.requiredNearbyPermissions(Build.VERSION_CODES.BAKLAVA)
		assertEquals(
			listOf(
				Manifest.permission.BLUETOOTH_ADVERTISE,
				Manifest.permission.BLUETOOTH_CONNECT,
				Manifest.permission.BLUETOOTH_SCAN,
				Manifest.permission.NEARBY_WIFI_DEVICES
			),
			api36
		)
		assertFalse(Manifest.permission.ACCESS_LOCAL_NETWORK in api36)

		val api37 = MeshService.requiredNearbyPermissions(37)
		assertEquals(
			listOf(
				Manifest.permission.BLUETOOTH_ADVERTISE,
				Manifest.permission.BLUETOOTH_CONNECT,
				Manifest.permission.BLUETOOTH_SCAN,
				Manifest.permission.NEARBY_WIFI_DEVICES,
				"android.permission.ACCESS_LOCAL_NETWORK"
			),
			api37
		)
	}
}

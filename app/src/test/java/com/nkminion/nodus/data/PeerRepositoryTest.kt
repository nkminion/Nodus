package com.nkminion.nodus.data

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PeerRepositoryTest {

	private val uuid1 = "11111111-1111-1111-1111-111111111111"
	private val uuid2 = "22222222-2222-2222-2222-222222222222"
	private val uuid3 = "33333333-3333-3333-3333-333333333333"

	@Before
	fun setUp() {
		PeerRepository.clearAll()
		PeerRepository.activeChatPeerUuid = null
	}

	@After
	fun tearDown() {
		PeerRepository.clearAll()
		PeerRepository.activeChatPeerUuid = null
	}

	@Test
	fun addOrUpdatePeer_insertsNewAndReplacesExistingInPlace() = runTest {
		val alice = Peer(displayName = "Alice", uuid = uuid1, isVerified = false, hops = 1)
		val bob = Peer(displayName = "Bob", uuid = uuid2, isVerified = true, hops = 2)
		val charlie = Peer(displayName = "Charlie", uuid = uuid3, isVerified = false, hops = 3)
		val bobUpdated = Peer(displayName = "Bob-2", uuid = uuid2, isVerified = false, hops = 4)

		val emissions = mutableListOf<List<Peer>>()
		val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
			PeerRepository.peers.take(5).toList(emissions)
		}

		PeerRepository.addOrUpdatePeer(alice)
		PeerRepository.addOrUpdatePeer(bob)
		PeerRepository.addOrUpdatePeer(charlie)
		PeerRepository.addOrUpdatePeer(bobUpdated)

		collectJob.join()

		assertEquals(listOf(alice, bobUpdated, charlie), PeerRepository.peers.value)
		assertEquals(
			listOf(
				emptyList(),
				listOf(alice),
				listOf(alice, bob),
				listOf(alice, bob, charlie),
				listOf(alice, bobUpdated, charlie)
			),
			emissions
		)
	}

	@Test
	fun updatePeerDisplayName_updatesOnlyMatchingPeer() {
		val alice = Peer(displayName = "Alice", uuid = uuid1, isVerified = false, hops = 1)
		val bob = Peer(displayName = "Bob", uuid = uuid2, isVerified = true, hops = 2)
		PeerRepository.addOrUpdatePeer(alice)
		PeerRepository.addOrUpdatePeer(bob)

		PeerRepository.updatePeerDisplayName(uuid1, "Alice Updated")
		PeerRepository.updatePeerDisplayName(uuid3, "Nonexistent")

		assertEquals(
			listOf(
				alice.copy(displayName = "Alice Updated"),
				bob
			),
			PeerRepository.peers.value
		)
	}

	@Test
	fun setPeerVerified_updatesVerificationFlagWithoutTouchingOtherFields() {
		val alice = Peer(displayName = "Alice", uuid = uuid1, isVerified = false, hops = 1)
		val bob = Peer(displayName = "Bob", uuid = uuid2, isVerified = false, hops = 3)
		PeerRepository.addOrUpdatePeer(alice)
		PeerRepository.addOrUpdatePeer(bob)

		PeerRepository.setPeerVerified(uuid1, true)
		assertEquals(
			listOf(alice.copy(isVerified = true), bob),
			PeerRepository.peers.value
		)

		PeerRepository.setPeerVerified(uuid1, false)
		PeerRepository.setPeerVerified(uuid3, true)
		assertEquals(listOf(alice, bob), PeerRepository.peers.value)
	}

	@Test
	fun removePeerByUUID_removesOnlyMatchingPeer() {
		val alice = Peer(displayName = "Alice", uuid = uuid1, isVerified = false, hops = 1)
		val bob = Peer(displayName = "Bob", uuid = uuid2, isVerified = true, hops = 2)
		val charlie = Peer(displayName = "Charlie", uuid = uuid3, isVerified = false, hops = 1)
		PeerRepository.addOrUpdatePeer(alice)
		PeerRepository.addOrUpdatePeer(bob)
		PeerRepository.addOrUpdatePeer(charlie)

		PeerRepository.removePeerByUUID(uuid2)
		assertEquals(listOf(alice, charlie), PeerRepository.peers.value)

		PeerRepository.removePeerByUUID("99999999-9999-9999-9999-999999999999")
		assertEquals(listOf(alice, charlie), PeerRepository.peers.value)
	}

	@Test
	fun showAndClearSasVerification_updatesStateFlow() = runTest {
		val emissions = mutableListOf<SasVerificationState?>()
		val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
			PeerRepository.activeSasVerification.take(4).toList(emissions)
		}

		PeerRepository.showSASVerification(uuid1, "ep-1", "042198")
		PeerRepository.showSASVerification(uuid2, "ep-2", "998123")
		PeerRepository.clearSasVerification()

		collectJob.join()

		assertNull(PeerRepository.activeSasVerification.value)
		assertEquals(
			listOf(
				null,
				SasVerificationState(uuid1, "ep-1", "042198"),
				SasVerificationState(uuid2, "ep-2", "998123"),
				null
			),
			emissions
		)
	}

	@Test
	fun clearAll_clearsPeersAndSasWhilePreservingActiveChatPeerUuid() {
		PeerRepository.addOrUpdatePeer(Peer("Alice", uuid1, isVerified = true, hops = 1))
		PeerRepository.addOrUpdatePeer(Peer("Bob", uuid2, isVerified = false, hops = 2))
		PeerRepository.showSASVerification(uuid1, "ep-1", "123456")
		PeerRepository.activeChatPeerUuid = uuid2

		PeerRepository.clearAll()

		assertEquals(emptyList<Peer>(), PeerRepository.peers.value)
		assertNull(PeerRepository.activeSasVerification.value)
		assertEquals(uuid2, PeerRepository.activeChatPeerUuid)
	}

	@Test
	fun emitMutualVerification_deliversMessagesToCollectors() = runTest {
		val events = mutableListOf<String>()
		val collectJob = launch(UnconfinedTestDispatcher(testScheduler)) {
			PeerRepository.mutualVerificationEvents.take(2).toList(events)
		}

		PeerRepository.emitMutualVerification("Verified Alice")
		PeerRepository.emitMutualVerification("Verified Bob")

		collectJob.join()
		assertEquals(listOf("Verified Alice", "Verified Bob"), events)
	}
}

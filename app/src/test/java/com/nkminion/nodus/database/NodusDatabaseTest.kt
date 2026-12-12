package com.nkminion.nodus.database

import androidx.room.Room
import com.nkminion.nodus.dao.MessageDao
import com.nkminion.nodus.dao.NodeDao
import com.nkminion.nodus.entity.MessageEntity
import com.nkminion.nodus.entity.NodeEntity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class NodusDatabaseTest {

	private lateinit var db: NodusDatabase
	private lateinit var nodeDao: NodeDao
	private lateinit var messageDao: MessageDao

	@Before
	fun setUp() {
		db = Room.inMemoryDatabaseBuilder(
			RuntimeEnvironment.getApplication(),
			NodusDatabase::class.java
		).allowMainThreadQueries().build()
		nodeDao = db.nodeDao()
		messageDao = db.messageDao()
	}

	@After
	fun tearDown() {
		db.close()
	}

	@Test
	fun nodeDao_insertIfAbsentUpdatesAndGetVerifiedNodes_preserveConflictsAndFilterTrust() = runBlocking {
		val uuidSas = "00000000-0000-0000-0000-000000000601"
		val uuidMutual = "00000000-0000-0000-0000-000000000602"
		val uuidUntrusted = "00000000-0000-0000-0000-000000000603"

		val original = NodeEntity(
			nodeId = uuidSas,
			displayName = "Alice Original",
			publicKey = "key-alice-1",
			trustStatus = "VerifiedSAS",
			lastSeen = 1000L
		)
		val rowId = nodeDao.insertNodeIfAbsent(original)
		assertTrue(rowId > 0L)

		// Conflict must ignore without clobbering existing columns
		val conflicting = NodeEntity(
			nodeId = uuidSas,
			displayName = "Alice Overwritten",
			publicKey = "key-alice-evil",
			trustStatus = "Untrusted",
			lastSeen = 9999L
		)
		assertEquals(-1L, nodeDao.insertNodeIfAbsent(conflicting))
		assertEquals(original, nodeDao.getNodeById(uuidSas))

		nodeDao.insertNode(
			NodeEntity(
				nodeId = uuidMutual,
				displayName = "Bob Mutual",
				publicKey = "key-bob",
				trustStatus = "VerifiedMutual",
				lastSeen = 2000L
			)
		)
		nodeDao.insertNode(
			NodeEntity(
				nodeId = uuidUntrusted,
				displayName = "Mallory",
				publicKey = "key-mallory",
				trustStatus = "Untrusted",
				lastSeen = 3000L
			)
		)

		nodeDao.updateDisplayName(uuidSas, "Alice Updated")
		nodeDao.updateLastSeen(uuidSas, 5000L)
		val updatedAlice = nodeDao.getNodeById(uuidSas)!!
		assertEquals("Alice Updated", updatedAlice.displayName)
		assertEquals(5000L, updatedAlice.lastSeen)
		assertEquals("key-alice-1", updatedAlice.publicKey)
		assertEquals("VerifiedSAS", updatedAlice.trustStatus)

		val verifiedIds = nodeDao.getVerifiedNodes().first().map { it.nodeId }.toSet()
		assertEquals(setOf(uuidSas, uuidMutual), verifiedIds)

		// Transitioning untrusted node to VerifiedSAS updates verified query
		nodeDao.insertNode(
			NodeEntity(
				nodeId = uuidUntrusted,
				displayName = "Mallory Now Verified",
				publicKey = "key-mallory",
				trustStatus = "VerifiedSAS",
				lastSeen = 6000L
			)
		)
		val verifiedIdsAfter = nodeDao.getVerifiedNodes().first().map { it.nodeId }.toSet()
		assertEquals(setOf(uuidSas, uuidMutual, uuidUntrusted), verifiedIdsAfter)
	}

	@Test
	fun messageDao_ordersChronologicallyAndScopesStatusUpdateByIdAndRecipient() = runBlocking {
		val myUuid = "00000000-0000-0000-0000-000000000700"
		val peerA = "00000000-0000-0000-0000-000000000701"
		val peerB = "00000000-0000-0000-0000-000000000702"

		val msgAOut2 = MessageEntity("m-a-300", myUuid, peerA, "third-out", 300L, "SENT")
		val msgAIn1 = MessageEntity("m-a-100", peerA, myUuid, "first-in", 100L, "DELIVERED")
		val msgAOut1 = MessageEntity("m-a-200", myUuid, peerA, "second-out", 200L, "SENT")
		val msgBOut1 = MessageEntity("m-b-400", myUuid, peerB, "peer-b-msg", 400L, "SENT")

		// Insert out of chronological order + attempt duplicate IGNORE on m-a-100
		messageDao.insertMessage(msgAOut2)
		messageDao.insertMessage(msgAIn1)
		messageDao.insertMessage(msgAOut1)
		messageDao.insertMessage(msgAIn1.copy(content = "clobbered", status = "SENT"))
		messageDao.insertMessage(msgBOut1)

		val peerAMessages = messageDao.getMessagesForPeer(peerA).first()
		assertEquals(listOf(msgAIn1, msgAOut1, msgAOut2), peerAMessages)

		// Wrong peer scope or unknown messageId must not mutate m-a-200
		messageDao.updateMessageStatus("m-a-200", peerB, "DELIVERED")
		messageDao.updateMessageStatus("nonexistent-id", peerA, "DELIVERED")
		val beforeMatch = messageDao.getMessagesForPeer(peerA).first().associateBy { it.messageId }
		assertEquals("SENT", beforeMatch["m-a-200"]?.status)
		assertEquals("SENT", beforeMatch["m-a-300"]?.status)

		// Matching messageId + recipientId updates only m-a-200
		messageDao.updateMessageStatus("m-a-200", peerA, "DELIVERED")
		val afterMatch = messageDao.getMessagesForPeer(peerA).first().associateBy { it.messageId }
		assertEquals("DELIVERED", afterMatch["m-a-200"]?.status)
		assertEquals("SENT", afterMatch["m-a-300"]?.status)
		assertEquals("SENT", messageDao.getMessagesForPeer(peerB).first().single().status)

		// Latest messaged peer ordering (peerB max 400 > peerA max 300)
		assertEquals(listOf(peerB, peerA), messageDao.getMessagedPeerIds(myUuid).first())
	}
}

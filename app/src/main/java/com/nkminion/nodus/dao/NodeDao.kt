package com.nkminion.nodus.dao

import kotlinx.coroutines.flow.Flow
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.nkminion.nodus.entity.NodeEntity

@Dao
interface NodeDao
{
	@Insert(onConflict = OnConflictStrategy.REPLACE)
	suspend fun insertNode(node: NodeEntity)

	@Insert(onConflict = OnConflictStrategy.IGNORE)
	suspend fun insertNodeIfAbsent(node: NodeEntity): Long

	@Query("SELECT * FROM nodes WHERE nodeId = :nodeId LIMIT 1")
	suspend fun getNodeById(nodeId: String) : NodeEntity?

	@Query("SELECT * FROM nodes WHERE trustStatus = 'VerifiedMutual' OR trustStatus = 'VerifiedSAS'")
	fun getVerifiedNodes() : Flow<List<NodeEntity>>

	@Query("UPDATE nodes SET lastSeen = :timestamp WHERE nodeId = :nodeId")
	suspend fun updateLastSeen(nodeId: String, timestamp: Long = System.currentTimeMillis())

	@Query("UPDATE nodes SET displayName = :displayName WHERE nodeId = :nodeId")
	suspend fun updateDisplayName(nodeId: String, displayName: String)
}
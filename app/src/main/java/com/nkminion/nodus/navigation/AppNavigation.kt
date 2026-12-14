package com.nkminion.nodus.navigation

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.nkminion.nodus.data.Peer
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.database.NodusDatabase
import com.nkminion.nodus.service.MeshService
import com.nkminion.nodus.ui.NavigationScreenContent
import com.nkminion.nodus.ui.SettingsScreenContent
import com.nkminion.nodus.ui.TextScreenContent

@Composable
fun AppNavigation(
	displayName: String,
	pendingChatPeerUuid: String? = null,
	onConsumedChatPeerUuid: () -> Unit = {}
)
{
	LaunchedEffect(displayName) {
		MeshService.instance?.updateSessionDisplayName(displayName)
	}

	val context = LocalContext.current
	val db = remember { NodusDatabase.getDBInstance(context) }
	val myUuid = remember(context)
	{
		context.getSharedPreferences("NodusPreferences", Context.MODE_PRIVATE)
			.getString("NodusUUID", null)
	}
	val navController = rememberNavController()
	val activeSas by PeerRepository.activeSasVerification.collectAsState()

	LaunchedEffect(pendingChatPeerUuid) {
		if (!pendingChatPeerUuid.isNullOrBlank())
		{
			val isValidUuid = MeshService.isCanonicalUuid(pendingChatPeerUuid)
			if (isValidUuid && pendingChatPeerUuid != myUuid)
			{
				navController.navigate("TextScreen/$pendingChatPeerUuid") {
					launchSingleTop = true
				}
			}
			onConsumedChatPeerUuid()
		}
	}

	NavHost(
		navController = navController,
		startDestination = "NavigationScreen"
	) {
		composable("NavigationScreen") {
			NavigationScreenContent(
				displayName = displayName,
				onPeerClick = { peer ->
					navController.navigate("TextScreen/${peer.uuid}"
					)
				},
				onSettingsClick = {
					navController.navigate("SettingsScreen") {
						launchSingleTop = true
					}
				}
			)
		}

		composable("SettingsScreen") {
			SettingsScreenContent(
				displayName = displayName,
				onBackClick = { navController.popBackStack() }
			)
		}

		composable(
			route = "TextScreen/{peerUUID}",
			arguments = listOf(
				navArgument(name = "peerUUID") {type = NavType.StringType}
			)
		) { backStackEntry ->
			val peerUUID = backStackEntry.arguments?.getString("peerUUID") ?: ""
			val livePeers by PeerRepository.peers.collectAsState()
			val peer = livePeers.firstOrNull { it.uuid == peerUUID }
			val savedNode by produceState<com.nkminion.nodus.entity.NodeEntity?>(initialValue = null, peerUUID)
			{
				value = db.nodeDao().getNodeById(peerUUID)
			}
			val isSavedVerified = savedNode?.let {
				it.trustStatus == "VerifiedSAS" || it.trustStatus == "VerifiedMutual"
			} ?: false
			TextScreenContent(
				peer = peer?: Peer(
					displayName = savedNode?.displayName ?: "Node-${peerUUID.take(5)}",
					uuid = peerUUID,
					isVerified = isSavedVerified,
					hops = 5
				),
				onBackClick = { navController.popBackStack() }
			)
		}
	}

	activeSas?.let { sasState ->
		val peers by PeerRepository.peers.collectAsState()
		val sasPeerName = peers.firstOrNull { it.uuid == sasState.peerUuid }?.displayName
		AlertDialog(
			containerColor = MaterialTheme.colorScheme.primaryContainer,
			onDismissRequest = {
				MeshService.instance?.rejectSasVerification(sasState.peerUuid, sasState.endpointId)
			},
			title = { Text("Compare Security Code") },
			text = {
				Column(
					horizontalAlignment = Alignment.CenterHorizontally,
					modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
				) {
					if (sasPeerName != null)
					{
						Text(
							text = sasPeerName,
							style = MaterialTheme.typography.titleMedium,
							color = MaterialTheme.colorScheme.onSurface
						)
					}
					Text(
						text = sasState.peerUuid,
						style = MaterialTheme.typography.bodySmall,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
					Spacer(modifier = Modifier.height(12.dp))
					Text(
						text = "Verify that this number matches the number on the other screen:",
						style = MaterialTheme.typography.bodyMedium
					)
					Spacer(modifier = Modifier.height(16.dp))
					Text(
						text = sasState.sasCode,
						fontSize = 32.sp,
						fontWeight = FontWeight.Bold,
						fontFamily = FontFamily.Monospace,
						letterSpacing = 4.sp,
						color = MaterialTheme.colorScheme.primary
					)
				}
			},
			confirmButton = {
				TextButton(
					onClick = {
						MeshService.instance?.confirmSasVerification(sasState.peerUuid, sasState.endpointId)
					}
				) {
					Text("Matches", color = MaterialTheme.colorScheme.onSurface)
				}
			},
			dismissButton = {
				TextButton(
					onClick = {
						MeshService.instance?.rejectSasVerification(sasState.peerUuid, sasState.endpointId)
					}
				) {
					Text("Mismatch / Cancel", color = MaterialTheme.colorScheme.error)
				}
			}
		)
	}
}
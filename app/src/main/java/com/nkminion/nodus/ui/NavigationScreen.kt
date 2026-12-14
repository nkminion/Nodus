package com.nkminion.nodus.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalRippleConfiguration
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RippleConfiguration
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults.topAppBarColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nkminion.nodus.R
import com.nkminion.nodus.data.Peer
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.database.NodusDatabase
import com.nkminion.nodus.service.MeshService
import com.nkminion.nodus.ui.theme.NodusTheme

@Composable
fun PeerListItem(peer: Peer, modifier: Modifier) {
	val statusText = if (peer.isVerified) "Verified" else "Unverified"
	val hopLabel = if (peer.hops > 4) "Offline" else if (peer.hops == 1) "1 hop" else "${peer.hops} hops"
	val circleColor = when {
		!peer.isVerified || peer.hops > 4 -> Color(0xFFFF0000)
		peer.hops > 1 -> Color(0xFFFFAE00)
		else -> Color(0xFF00FF60)
	}
	Card(
		modifier = modifier
			.fillMaxWidth()
			.padding(horizontal = 16.dp, vertical = 4.dp),
		colors = CardColors(
			containerColor = MaterialTheme.colorScheme.primaryContainer,
			contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
			disabledContainerColor = MaterialTheme.colorScheme.onSurfaceVariant,
			disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
		),
		shape = RectangleShape
	) {
		Row(
			modifier = Modifier
				.fillMaxWidth()
				.padding(16.dp),
			horizontalArrangement = Arrangement.spacedBy(12.dp),
			verticalAlignment = Alignment.CenterVertically
		) {
			Box(
				modifier = Modifier
					.size(10.dp)
					.background(color = circleColor, shape = CircleShape)
			)
			Column {
				Text(
					text = peer.displayName,
					style = MaterialTheme.typography.bodyLarge,
					color = MaterialTheme.colorScheme.onSurface,
					maxLines = 1,
					overflow = TextOverflow.Ellipsis
				)
				Text(
					text = "$statusText ($hopLabel)",
					style = MaterialTheme.typography.bodySmall,
					color = MaterialTheme.colorScheme.onSurfaceVariant
				)
			}
		}
	}
}

@Composable
fun NavigationScreenContent(
	displayName: String,
	onPeerClick: (Peer) -> Unit,
	onSettingsClick: () -> Unit = {}
)
{
	val context = LocalContext.current
	val db = remember { NodusDatabase.getDBInstance(context) }
	val prefs = remember { context.getSharedPreferences("NodusPreferences", Context.MODE_PRIVATE) }
	var myUuid by remember { mutableStateOf(prefs.getString("NodusUUID", "") ?: "") }
	DisposableEffect(prefs)
	{
		val listener = SharedPreferences.OnSharedPreferenceChangeListener { sharedPrefs, key ->
			if (key == "NodusUUID")
			{
				myUuid = sharedPrefs.getString("NodusUUID", "") ?: ""
			}
		}
		prefs.registerOnSharedPreferenceChangeListener(listener)
		onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
	}
	val snackbarHostState = remember { SnackbarHostState() }
	var selectedTab by rememberSaveable { mutableIntStateOf(0) }

	var selectedUnverifiedPeerUuid by rememberSaveable { mutableStateOf<String?>(null) }
	val customRipple = RippleConfiguration(color = MaterialTheme.colorScheme.secondary)

	val peers by PeerRepository.peers.collectAsState()
	val savedNodesFlow = remember(db) { db.nodeDao().getVerifiedNodes() }
	val messagedPeerIdsFlow = remember(db, myUuid) { db.messageDao().getMessagedPeerIds(myUuid) }
	val savedNodes by savedNodesFlow.collectAsState(initial = emptyList())
	val messagedPeerIds by messagedPeerIdsFlow.collectAsState(initial = emptyList())

	LaunchedEffect(Unit) {
		PeerRepository.mutualVerificationEvents.collect { message ->
			snackbarHostState.showSnackbar(message)
		}
	}

	val historyPeers = remember(messagedPeerIds, savedNodes, peers)
	{
		val savedById = savedNodes.associateBy { it.nodeId }
		messagedPeerIds.map { peerId ->
			val node = savedById[peerId]
			val live = peers.firstOrNull { it.uuid == peerId }
			val liveName = live?.displayName?.takeUnless { it.startsWith("Node-") }
			val isVerified = node?.let {
				it.trustStatus == "VerifiedSAS" || it.trustStatus == "VerifiedMutual"
			} ?: false
			Peer(
				displayName = liveName?: node?.displayName ?: "Node-${peerId.take(5)}",
				uuid = peerId,
				isVerified = isVerified,
				hops = live?.hops ?: 5
			)
		}
	}
	val displayedPeers = if (selectedTab == 0) peers else historyPeers
	val selectedUnverifiedPair = selectedUnverifiedPeerUuid?.let { uuid ->
		displayedPeers.firstOrNull { it.uuid == uuid && !it.isVerified }
	}

	LaunchedEffect(selectedUnverifiedPeerUuid, selectedUnverifiedPair) {
		if (selectedUnverifiedPeerUuid != null && selectedUnverifiedPair == null)
		{
			selectedUnverifiedPeerUuid = null
		}
	}

	Scaffold(
		snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
		topBar = {
			TopAppBar(
				colors = topAppBarColors(
					containerColor = MaterialTheme.colorScheme.primaryContainer,
					titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
				),
				title = {
					Text(
						text = displayName,
						textAlign = TextAlign.Center,
						modifier = Modifier
							.fillMaxWidth()
					)
				},
				navigationIcon = {
					Spacer(modifier = Modifier.size(48.dp))
				},
				actions = {
					IconButton(onClick = onSettingsClick) {
						Icon(
							painter = painterResource(id = R.drawable.settings_48px),
							contentDescription = "Settings",
							tint = MaterialTheme.colorScheme.onPrimaryContainer
						)
					}
				}
			)
		},
	) { innerPadding ->
		LazyColumn(modifier = Modifier
			.padding(innerPadding)
			.fillMaxHeight()
			.fillMaxWidth(),
		) {
			item {
				Row(
					modifier = Modifier
						.fillMaxWidth(),
					horizontalArrangement = Arrangement.Start
				) {
					CompositionLocalProvider(LocalRippleConfiguration provides customRipple)
					{
						TextButton(
							onClick = { selectedTab = 0 },
							modifier = Modifier.weight(1f),
							colors = ButtonDefaults.textButtonColors(
								containerColor = if (selectedTab == 0) {
									MaterialTheme.colorScheme.secondaryContainer
								}
								else {
									MaterialTheme.colorScheme.primaryContainer
								},
								contentColor = MaterialTheme.colorScheme.onPrimaryContainer
							),
							shape = RectangleShape
						) {
							Text("Nearby")
						}
						TextButton(
							onClick = { selectedTab = 1 },
							modifier = Modifier.weight(1f),
							colors = ButtonDefaults.textButtonColors(
								containerColor = if (selectedTab == 1) {
									MaterialTheme.colorScheme.secondaryContainer
								}
								else
								{
									MaterialTheme.colorScheme.primaryContainer
								},
								contentColor = MaterialTheme.colorScheme.onPrimaryContainer
							),
							shape = RectangleShape
						) {
							Text("History")
						}
					}
				}
			}

			items(displayedPeers, key = { it.uuid }) { peer ->
				PeerListItem(
					peer = peer,
					modifier = Modifier.clickable {
						if (peer.isVerified)
						{
							onPeerClick(peer)
						}
						else
						{
							selectedUnverifiedPeerUuid = peer.uuid
						}
					}
				)
			}
		}
	}

	selectedUnverifiedPair?.let { peer ->
		AlertDialog(
			containerColor = MaterialTheme.colorScheme.primaryContainer,
			onDismissRequest = {
				selectedUnverifiedPeerUuid = null
			},
			title = {
				Text("Verification Required")
			},
			text = {
				Text("${peer.displayName} is unverified. Perform a verification check or verify via mutual nodes to message them.")
			},
			confirmButton = {
				TextButton(
					onClick = {
						MeshService.instance?.verifyPeer(peer.uuid)
						selectedUnverifiedPeerUuid = null
					}
				) {
					Text(
						text = "Verify",
						color = MaterialTheme.colorScheme.onSurface
					)
				}
			},
			dismissButton = {
				TextButton(
					onClick = {
						selectedUnverifiedPeerUuid = null
					}
				) {
					Text(
						text = "Cancel",
						color = MaterialTheme.colorScheme.onSurface
					)
				}
			}
		)
	}
}

@Preview(showBackground = true)
@Composable
fun NavigationScreenPreview() {
	NodusTheme(dynamicColor = false)
	{
		NavigationScreenContent(displayName = "nkminion", onPeerClick = {})
	}
}
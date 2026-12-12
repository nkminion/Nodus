package com.nkminion.nodus

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.nkminion.nodus.navigation.AppNavigation
import com.nkminion.nodus.service.MeshService
import com.nkminion.nodus.ui.LoginScreenContent
import com.nkminion.nodus.ui.theme.NodusTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity()
{
	private var pendingChatPeerUuid by mutableStateOf<String?>(null)
	private var isQuittingApp = false

	private fun exitFromServiceQuit()
	{
		isQuittingApp = true
		if (isFinishing || isDestroyed) return
		try
		{
			finishAndRemoveTask()
		}
		catch (_: Exception)
		{
			finish()
		}
		if (!isFinishing)
		{
			finish()
		}
	}

	private fun hasRequiredMeshPermissions(): Boolean
	{
		val required = mutableListOf(
			android.Manifest.permission.BLUETOOTH_ADVERTISE,
			android.Manifest.permission.BLUETOOTH_CONNECT,
			android.Manifest.permission.BLUETOOTH_SCAN
		)
		if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
		{
			required.add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
		}
		else
		{
					required.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
		}
		return required.all {
			ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
		}
	}
	private fun startMeshService()
	{
		if (isQuittingApp || MeshService.isQuitting) return
		val serviceIntent = Intent(this, MeshService::class.java)
		ContextCompat.startForegroundService(this, serviceIntent)
	}
	private val requestPermissionsLauncher = registerForActivityResult(
		ActivityResultContracts.RequestMultiplePermissions()
	) {
		if (isQuittingApp || MeshService.isQuitting) return@registerForActivityResult
		if (hasRequiredMeshPermissions())
		{
			startMeshService()
		}
		else
		{
			Toast.makeText(this, "Please enable permissions in order to use the app", Toast.LENGTH_LONG).show()
		}
	}
	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		isQuittingApp = false
		MeshService.resetQuitState()
		lifecycleScope.launch {
			MeshService.quitEvents.collect {
				exitFromServiceQuit()
			}
		}
		pendingChatPeerUuid = intent?.getStringExtra("NAVIGATE_TO_PEER")
		val missingPermissions = mutableListOf<String>()
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
		{
			if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
			{
				missingPermissions.add(android.Manifest.permission.ACCESS_FINE_LOCATION)
			}
			if (ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED)
			{
				missingPermissions.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
			}
		}
		if (ContextCompat.checkSelfPermission(this,android.Manifest.permission.BLUETOOTH_ADVERTISE) != PackageManager.PERMISSION_GRANTED)
		{
			missingPermissions.add(android.Manifest.permission.BLUETOOTH_ADVERTISE)
		}
		if (ContextCompat.checkSelfPermission(this,android.Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
		{
			missingPermissions.add(android.Manifest.permission.BLUETOOTH_CONNECT)
		}
		if (ContextCompat.checkSelfPermission(this,android.Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
		{
			missingPermissions.add(android.Manifest.permission.BLUETOOTH_SCAN)
		}
		if ((Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU))
		{
			if (ContextCompat.checkSelfPermission(this,android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
			{
				missingPermissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
			}
			if (ContextCompat.checkSelfPermission(this,android.Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED)
			{
				missingPermissions.add(android.Manifest.permission.NEARBY_WIFI_DEVICES)
			}
		}
		if (missingPermissions.isNotEmpty())
		{
			requestPermissionsLauncher.launch(missingPermissions.toTypedArray())
		}
		if (hasRequiredMeshPermissions())
		{
			startMeshService()
		}
		enableEdgeToEdge()
		val savedDisplayName = getSharedPreferences("NodusPreferences", MODE_PRIVATE)
			.getString("NodusDisplayName", null)
			?.let { MeshService.sanitizeDisplayName(it) }
		setContent()
		{
			NodusTheme(dynamicColor = false)
			{
				AppRouter(
					initialDisplayName = if (pendingChatPeerUuid != null) savedDisplayName else null,
					savedDisplayName = savedDisplayName,
					onSaveDisplayName = { name ->
						getSharedPreferences("NodusPreferences", MODE_PRIVATE)
							.edit { putString("NodusDisplayName", name) }
					},
					pendingChatPeerUuid = pendingChatPeerUuid,
					onConsumedChatPeerUuid = {
						pendingChatPeerUuid = null
						intent?.removeExtra("NAVIGATE_TO_PEER")
					}
				)
			}
		}
	}

	override fun onResume()
	{
		super.onResume()
		if (isQuittingApp || MeshService.isQuitting)
		{
			if (MeshService.isQuitting) exitFromServiceQuit()
			return
		}
		if (hasRequiredMeshPermissions())
		{
			val service = MeshService.instance
			if (service == null) startMeshService() else service.startMesh()
		}
	}

	override fun onWindowFocusChanged(hasFocus: Boolean)
	{
		super.onWindowFocusChanged(hasFocus)
		if (isQuittingApp || MeshService.isQuitting)
		{
			if (MeshService.isQuitting) exitFromServiceQuit()
			return
		}
		if (hasFocus && MeshService.instance == null && hasRequiredMeshPermissions())
		{
			startMeshService()
		}
	}

	override fun onNewIntent(intent: Intent)
	{
		super.onNewIntent(intent)
		setIntent(intent)
		pendingChatPeerUuid = intent.getStringExtra("NAVIGATE_TO_PEER")
	}
}

@Composable
fun AppRouter(
	initialDisplayName: String?,
	savedDisplayName: String?,
	onSaveDisplayName: (String) -> Unit,
	pendingChatPeerUuid: String?,
	onConsumedChatPeerUuid: () -> Unit
) {
	var displayName by rememberSaveable { mutableStateOf(initialDisplayName) }
	LaunchedEffect(pendingChatPeerUuid, savedDisplayName)
	{
		if (displayName == null && pendingChatPeerUuid != null && savedDisplayName != null)
		{
			displayName = savedDisplayName
		}
	}

	if (displayName == null)
	{
		LoginScreenContent(
			onSubmit = { enteredName ->
				val safeName = MeshService.sanitizeDisplayName(enteredName) ?: "Node"
				onSaveDisplayName(safeName)
				displayName = safeName
			}
		)
	}
	else
	{
		val userName: String = displayName ?: "placeholder"
		AppNavigation(
			displayName = userName,
			pendingChatPeerUuid = pendingChatPeerUuid,
			onConsumedChatPeerUuid = onConsumedChatPeerUuid
		)
	}
}
package com.nkminion.nodus

import android.app.AlertDialog
import android.app.ForegroundServiceStartNotAllowedException
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.nkminion.nodus.logging.DiagnosticLogger
import com.nkminion.nodus.navigation.AppNavigation
import com.nkminion.nodus.service.MeshService
import com.nkminion.nodus.ui.LoginScreenContent
import com.nkminion.nodus.ui.theme.NodusTheme
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity()
{
	private var pendingChatPeerUuid by mutableStateOf<String?>(null)
	private var isQuittingApp = false
	private var hasPromptedPermissionsThisLaunch = false
	private var hasStoppedSinceCreate = false
	private var hasLoggedClose = false
	private var permissionRecoveryDialog: AlertDialog? = null

	private fun logAppCloseOnce(reason: String)
	{
		if (hasLoggedClose) return
		hasLoggedClose = true
		DiagnosticLogger.logEvent("APP_CLOSE", "reason=$reason")
	}

	private fun finishCleanly()
	{
		isQuittingApp = true
		dismissPermissionRecoveryDialog()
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

	private fun exitFromServiceQuit()
	{
		hasLoggedClose = true
		finishCleanly()
	}

	private fun dismissPermissionRecoveryDialog()
	{
		permissionRecoveryDialog?.dismiss()
		permissionRecoveryDialog = null
	}

	private fun openAppSettings()
	{
		val intent = Intent(
			Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
			Uri.fromParts("package", packageName, null)
		)
		startActivity(intent)
	}

	private fun showPermissionRecoveryDialog()
	{
		if (isFinishing || isDestroyed) return
		if (permissionRecoveryDialog?.isShowing == true) return
		val message = if (Build.VERSION.SDK_INT >= 37)
		{
			"Nearby Devices and Local Network permissions are disabled in system settings. Enable them in Settings to run Nodus."
		}
		else
		{
			"Nearby Devices permissions are disabled in system settings. Enable them in Settings to run Nodus."
		}
		val dialog = AlertDialog.Builder(this)
			.setTitle("Permissions Required")
			.setMessage(message)
			.setCancelable(false)
			.setPositiveButton("Open Settings", null)
			.setNegativeButton("Exit") { _, _ ->
				logAppCloseOnce("PERMISSION_DENIED")
				finishCleanly()
			}
			.create()
		permissionRecoveryDialog = dialog
		dialog.show()
		dialog.getButton(DialogInterface.BUTTON_POSITIVE)?.setOnClickListener {
			openAppSettings()
		}
	}

	private fun showPermissionDeniedToastAndExit()
	{
		val message = if (Build.VERSION.SDK_INT >= 37)
		{
			"Nearby and Local Network permissions are required to run Nodus"
		}
		else
		{
			"Nearby permissions are required to run Nodus"
		}
		Toast.makeText(this, message, Toast.LENGTH_LONG).show()
		logAppCloseOnce("PERMISSION_DENIED")
		finishCleanly()
	}

	private fun hasRequiredMeshPermissions(): Boolean = MeshService.hasRequiredMeshPermissions(this)

	private fun requestedPermissionsForLaunch(): List<String>
	{
		val requested = MeshService.requiredNearbyPermissions().toMutableList()
		if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU)
		{
			requested.add(android.Manifest.permission.ACCESS_COARSE_LOCATION)
		}
		else
		{
			requested.add(android.Manifest.permission.POST_NOTIFICATIONS)
		}
		return requested
	}
	private fun startMeshService()
	{
		if (isQuittingApp || MeshService.isQuitting) return
		dismissPermissionRecoveryDialog()
		val serviceIntent = Intent(this, MeshService::class.java)
		try
		{
			ContextCompat.startForegroundService(this, serviceIntent)
		}
		catch (e: ForegroundServiceStartNotAllowedException)
		{
			DiagnosticLogger.logError("APP_SERVICE_START", "ForegroundServiceStartNotAllowedException starting MeshService", e)
		}
		catch (e: SecurityException)
		{
			DiagnosticLogger.logError("APP_SERVICE_START", "SecurityException starting MeshService", e)
		}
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
			val missingRequired = MeshService.requiredNearbyPermissions().filter {
				ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
			}
			val isPermanentlyDenied = hasPromptedPermissionsThisLaunch &&
				missingRequired.isNotEmpty() &&
				missingRequired.all { !ActivityCompat.shouldShowRequestPermissionRationale(this, it) }
			if (isPermanentlyDenied)
			{
				showPermissionRecoveryDialog()
			}
			else
			{
				showPermissionDeniedToastAndExit()
			}
		}
	}
	override fun onCreate(savedInstanceState: Bundle?)
	{
		super.onCreate(savedInstanceState)
		DiagnosticLogger.init(applicationContext)
		isQuittingApp = false
		hasPromptedPermissionsThisLaunch = false
		hasStoppedSinceCreate = false
		hasLoggedClose = false
		MeshService.resetQuitState()
		val (versionName, versionCode) = DiagnosticLogger.getAppVersion(this)
		DiagnosticLogger.logEvent(
			"APP_OPEN",
			"version=$versionName ($versionCode), sdk=${Build.VERSION.SDK_INT}, device=${Build.MANUFACTURER} ${Build.MODEL}, hasMeshPermissions=${hasRequiredMeshPermissions()}, recreated=${savedInstanceState != null}"
		)
		lifecycleScope.launch {
			MeshService.quitEvents.collect {
				exitFromServiceQuit()
			}
		}
		pendingChatPeerUuid = intent?.getStringExtra("NAVIGATE_TO_PEER")
		val missingPermissions = requestedPermissionsForLaunch().filter {
			ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
		}
		if (missingPermissions.isNotEmpty() && !hasPromptedPermissionsThisLaunch)
		{
			hasPromptedPermissionsThisLaunch = true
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
			dismissPermissionRecoveryDialog()
			val service = MeshService.instance
			if (service == null) startMeshService() else service.startMesh()
		}
	}

	override fun onStart()
	{
		super.onStart()
		if (hasStoppedSinceCreate && !isChangingConfigurations)
		{
			DiagnosticLogger.logEvent("APP_FOREGROUND", "MainActivity returned to foreground")
		}
		hasStoppedSinceCreate = false
	}

	override fun onStop()
	{
		if (!isChangingConfigurations)
		{
			hasStoppedSinceCreate = true
			DiagnosticLogger.logEvent("APP_BACKGROUND", "MainActivity entered background")
		}
		super.onStop()
	}

	override fun onDestroy()
	{
		dismissPermissionRecoveryDialog()
		if (isFinishing && !isChangingConfigurations)
		{
			logAppCloseOnce("ACTIVITY_FINISH")
		}
		super.onDestroy()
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
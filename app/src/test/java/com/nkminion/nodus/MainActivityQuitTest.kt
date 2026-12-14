package com.nkminion.nodus

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Looper
import android.provider.Settings
import com.nkminion.nodus.data.Peer
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.service.FakeMeshNetwork
import com.nkminion.nodus.service.FakeMeshTransport
import com.nkminion.nodus.service.InMemoryKeyStore
import com.nkminion.nodus.service.InMemoryMessageDao
import com.nkminion.nodus.service.InMemoryNodeDao
import com.nkminion.nodus.service.MeshService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowToast
import org.robolectric.util.ReflectionHelpers

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class MainActivityQuitTest {

	private lateinit var app: Application
	private lateinit var network: FakeMeshNetwork

	@Before
	fun setUp() {
		Dispatchers.setMain(Dispatchers.Unconfined)
		app = RuntimeEnvironment.getApplication()
		shadowOf(app).grantPermissions(
			Manifest.permission.BLUETOOTH_ADVERTISE,
			Manifest.permission.BLUETOOTH_CONNECT,
			Manifest.permission.BLUETOOTH_SCAN,
			Manifest.permission.NEARBY_WIFI_DEVICES,
			Manifest.permission.POST_NOTIFICATIONS
		)
		MeshService.resetQuitState()
		PeerRepository.clearAll()
		ShadowToast.reset()
		ShadowAlertDialog.reset()
		network = FakeMeshNetwork()
	}

	@After
	fun tearDown() {
		network.shutDown()
		shadowOf(Looper.getMainLooper()).idle()
		ShadowAlertDialog.reset()
		ShadowToast.reset()
		PeerRepository.clearAll()
		MeshService.resetQuitState()
		Dispatchers.resetMain()
	}

	private fun dispatchDeniedPermissionsResult(activity: MainActivity): List<String> {
		val permRequest = shadowOf(activity).nextStartedActivityForResult
		assertNotNull("Expected runtime permission request launch", permRequest)
		assertEquals(
			"android.content.pm.action.REQUEST_PERMISSIONS",
			permRequest!!.intent.action
		)
		val requestedPerms = permRequest.intent.getStringArrayExtra(
			"android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"
		) ?: emptyArray()
		assertTrue("Expected at least one requested permission", requestedPerms.isNotEmpty())
		@Suppress("DEPRECATION")
		activity.onRequestPermissionsResult(
			permRequest.requestCode,
			requestedPerms,
			IntArray(requestedPerms.size) { PackageManager.PERMISSION_DENIED }
		)
		shadowOf(Looper.getMainLooper()).idle()
		return requestedPerms.toList()
	}

	@Test
	fun quitAppAction_stopsMeshAndFinishesForegroundActivityWithoutRestartOnShadeClose() {
		val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
		val activity = activityController.get()

		val initialServiceIntent = shadowOf(activity).nextStartedService
		assertEquals(MeshService::class.qualifiedName, initialServiceIntent?.component?.className)
		while (shadowOf(activity).nextStartedService != null) {
			// drain any onResume/focus start intents before testing quit
		}

		val node = network.createNode("Alice", "00000000-0000-0000-0000-000000000201")
		PeerRepository.addOrUpdatePeer(Peer("Bob", "00000000-0000-0000-0000-000000000202", true, 1))
		assertTrue(node.transport.advertisingCallback != null)
		assertTrue(node.transport.discoveryCallback != null)

		val stopIntent = Intent(app, MeshService::class.java).apply {
			action = "ACTION_STOP_SERVICE"
		}
		val startResult = node.service.onStartCommand(stopIntent, 0, 1)
		shadowOf(Looper.getMainLooper()).idle()

		assertEquals(Service.START_NOT_STICKY, startResult)
		assertTrue(MeshService.isQuitting)
		assertTrue(shadowOf(node.service).isStoppedBySelf)
		assertNull(node.transport.advertisingCallback)
		assertNull(node.transport.discoveryCallback)
		assertTrue(node.transport.endpointPayloadCallbacks.isEmpty())
		assertTrue(PeerRepository.peers.value.isEmpty())
		assertTrue(activity.isFinishing)

		// Simulate notification shade closing while activity is still transitioning out
		activity.onWindowFocusChanged(true)
		activityController.pause().resume()
		shadowOf(Looper.getMainLooper()).idle()

		assertNull(shadowOf(activity).nextStartedService)
		assertNull(node.transport.advertisingCallback)
		assertNull(node.transport.discoveryCallback)
	}

	@Test
	fun manualRelaunchAfterQuit_resetsQuitGuardAndStartsMeshServiceNormally() {
		val firstController = Robolectric.buildActivity(MainActivity::class.java).setup()
		val firstActivity = firstController.get()
		while (shadowOf(firstActivity).nextStartedService != null) {
			// drain initial start intents
		}

		val node = network.createNode("Alice", "00000000-0000-0000-0000-000000000203")
		val stopIntent = Intent(app, MeshService::class.java).apply {
			action = "ACTION_STOP_SERVICE"
		}
		node.service.onStartCommand(stopIntent, 0, 1)
		shadowOf(Looper.getMainLooper()).idle()
		assertTrue(MeshService.isQuitting)
		assertTrue(firstActivity.isFinishing)

		node.service.onDestroy()

		val relaunchController = Robolectric.buildActivity(MainActivity::class.java).setup()
		val relaunched = relaunchController.get()
		shadowOf(Looper.getMainLooper()).idle()

		assertFalse(MeshService.isQuitting)
		assertFalse(relaunched.isFinishing)
		assertEquals(
			MeshService::class.qualifiedName,
			shadowOf(relaunched).nextStartedService?.component?.className
		)
	}

	@Test
	fun api37_requiresAndRequestsAccessLocalNetworkBeforeStartingMeshServiceAndMeshTransport() {
		val pkgInfo = app.packageManager.getPackageInfo(
			app.packageName,
			PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS.toLong())
		)
		assertTrue(
			"AndroidManifest must declare ACCESS_LOCAL_NETWORK",
			pkgInfo.requestedPermissions?.contains(Manifest.permission.ACCESS_LOCAL_NETWORK) == true
		)

		val originalSdk = Build.VERSION.SDK_INT
		ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
		try {
			// BT + NEARBY_WIFI_DEVICES + POST_NOTIFICATIONS granted in setUp(), but ACCESS_LOCAL_NETWORK not granted yet
			assertFalse(MeshService.hasRequiredMeshPermissions(app))

			val activityController = Robolectric.buildActivity(MainActivity::class.java).setup()
			val activity = activityController.get()
			shadowOf(Looper.getMainLooper()).idle()

			assertNull(
				"MainActivity must not start MeshService on API 37 without ACCESS_LOCAL_NETWORK",
				shadowOf(activity).nextStartedService
			)
			val permRequest = shadowOf(activity).nextStartedActivityForResult
			assertNotNull(permRequest)
			assertEquals(
				"android.content.pm.action.REQUEST_PERMISSIONS",
				permRequest!!.intent.action
			)
			val requestedPerms = permRequest.intent.getStringArrayExtra(
				"android.content.pm.extra.REQUEST_PERMISSIONS_NAMES"
			)?.toList().orEmpty()
			assertTrue(Manifest.permission.ACCESS_LOCAL_NETWORK in requestedPerms)

			// Direct MeshService.startMesh() guard must also skip advertising/discovery until granted
			val transport = FakeMeshTransport(network, "00000000-0000-0000-0000-000000000204")
			val guardedService = Robolectric.buildService(MeshService::class.java).get()
			guardedService.initForTest(
				uuid = "00000000-0000-0000-0000-000000000204",
				displayName = "Api37Node",
				transport = transport,
				nodeDao = InMemoryNodeDao(),
				messageDao = InMemoryMessageDao(),
				keyStore = InMemoryKeyStore(),
				enforcePermissions = true
			)
			guardedService.startMesh()
			assertNull(transport.advertisingCallback)
			assertNull(transport.discoveryCallback)

			// Grant ACCESS_LOCAL_NETWORK -> both MainActivity and MeshService.startMesh() proceed cleanly
			shadowOf(app).grantPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
			assertTrue(MeshService.hasRequiredMeshPermissions(app))

			guardedService.startMesh()
			assertTrue(transport.advertisingCallback != null)
			assertTrue(transport.discoveryCallback != null)
			guardedService.onDestroy()

			activityController.pause().resume()
			shadowOf(Looper.getMainLooper()).idle()
			assertEquals(
				MeshService::class.qualifiedName,
				shadowOf(activity).nextStartedService?.component?.className
			)
		} finally {
			ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
		}
	}

	@Test
	fun firstTimePermissionDenial_showsToastFinishesWithoutSettingServiceQuitting_andRelaunchStartsNormally() {
		shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
		shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(
			Manifest.permission.BLUETOOTH_ADVERTISE,
			true
		)

		val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
		val activity = controller.get()
		assertNull(shadowOf(activity).nextStartedService)

		val requestedPerms = dispatchDeniedPermissionsResult(activity)
		assertTrue(Manifest.permission.BLUETOOTH_ADVERTISE in requestedPerms)
		assertTrue(
			ShadowToast.getTextOfLatestToast().orEmpty()
				.contains("Nearby permissions are required to run Nodus")
		)
		assertNull(ShadowAlertDialog.getLatestAlertDialog())
		assertNull(shadowOf(activity).nextStartedService)
		assertTrue(activity.isFinishing)
		assertFalse(MeshService.isQuitting)
		controller.pause().stop().destroy()

		shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
		val relaunchedController = Robolectric.buildActivity(MainActivity::class.java).setup()
		val relaunched = relaunchedController.get()
		assertFalse(relaunched.isFinishing)
		assertEquals(
			MeshService::class.qualifiedName,
			shadowOf(relaunched).nextStartedService?.component?.className
		)
		relaunchedController.pause().stop().destroy()
	}

	@Test
	fun permanentDenial_showsSettingsAndExitDialog_openSettingsLaunchesAppDetailsAndExitFinishes() {
		shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
		shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(
			Manifest.permission.BLUETOOTH_ADVERTISE,
			false
		)

		val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
		val activity = controller.get()
		dispatchDeniedPermissionsResult(activity)

		val dialog = ShadowAlertDialog.getLatestAlertDialog()
		assertNotNull(dialog)
		assertTrue(dialog!!.isShowing)
		assertFalse(activity.isFinishing)
		assertNull(shadowOf(activity).nextStartedService)

		dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		val settingsIntent = shadowOf(activity).nextStartedActivity
		assertNotNull(settingsIntent)
		assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, settingsIntent!!.action)
		assertEquals("package:${app.packageName}", settingsIntent.dataString)
		assertTrue(dialog.isShowing)
		assertFalse(activity.isFinishing)

		dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()

		assertFalse(dialog.isShowing)
		assertTrue(activity.isFinishing)
		assertFalse(MeshService.isQuitting)
		assertNull(shadowOf(activity).nextStartedService)
		controller.pause().stop().destroy()
	}

	@Test
	fun returningFromSettingsAfterGrantingPermissions_dismissesDialogAndStartsMeshService() {
		shadowOf(app).denyPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
		shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(
			Manifest.permission.BLUETOOTH_ADVERTISE,
			false
		)

		val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
		val activity = controller.get()
		dispatchDeniedPermissionsResult(activity)

		val dialog = ShadowAlertDialog.getLatestAlertDialog()
		assertNotNull(dialog)
		assertTrue(dialog!!.isShowing)

		dialog.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
		shadowOf(Looper.getMainLooper()).idle()
		assertNotNull(shadowOf(activity).nextStartedActivity)

		shadowOf(app).grantPermissions(Manifest.permission.BLUETOOTH_ADVERTISE)
		controller.pause().resume()
		shadowOf(Looper.getMainLooper()).idle()

		assertFalse(dialog.isShowing)
		assertFalse(activity.isFinishing)
		assertEquals(
			MeshService::class.qualifiedName,
			shadowOf(activity).nextStartedService?.component?.className
		)
		controller.pause().stop().destroy()
	}

	@Test
	fun api37_denyingAccessLocalNetwork_triggersToastAndCleanExitWithoutStartingService() {
		val originalSdk = Build.VERSION.SDK_INT
		ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 37)
		try {
			shadowOf(app).denyPermissions(Manifest.permission.ACCESS_LOCAL_NETWORK)
			shadowOf(app.packageManager).setShouldShowRequestPermissionRationale(
				Manifest.permission.ACCESS_LOCAL_NETWORK,
				true
			)

			val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
			val activity = controller.get()
			assertNull(shadowOf(activity).nextStartedService)

			val requestedPerms = dispatchDeniedPermissionsResult(activity)
			assertTrue(Manifest.permission.ACCESS_LOCAL_NETWORK in requestedPerms)
			assertTrue(ShadowToast.getTextOfLatestToast().orEmpty().contains("Local Network"))
			assertNull(ShadowAlertDialog.getLatestAlertDialog())
			assertNull(shadowOf(activity).nextStartedService)
			assertTrue(activity.isFinishing)
			assertFalse(MeshService.isQuitting)
			controller.pause().stop().destroy()
		} finally {
			ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", originalSdk)
		}
	}
}

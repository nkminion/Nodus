package com.nkminion.nodus

import android.Manifest
import android.app.Application
import android.app.Service
import android.content.Intent
import android.os.Looper
import com.nkminion.nodus.data.Peer
import com.nkminion.nodus.data.PeerRepository
import com.nkminion.nodus.service.FakeMeshNetwork
import com.nkminion.nodus.service.MeshService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
		network = FakeMeshNetwork()
	}

	@After
	fun tearDown() {
		network.shutDown()
		shadowOf(Looper.getMainLooper()).idle()
		PeerRepository.clearAll()
		MeshService.resetQuitState()
		Dispatchers.resetMain()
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
}

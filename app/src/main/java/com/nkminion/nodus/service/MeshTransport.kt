package com.nkminion.nodus.service

import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.tasks.Task

internal interface MeshTransport
{
	fun sendPayload(endpointId: String, payload: Payload): Task<Void>
	fun disconnectFromEndpoint(endpointId: String)
	fun acceptConnection(endpointId: String, payloadCallback: PayloadCallback): Task<Void>
	fun rejectConnection(endpointId: String): Task<Void>
	fun requestConnection(
		name: String,
		endpointId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback
	): Task<Void>
	fun startAdvertising(
		name: String,
		serviceId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback,
		options: AdvertisingOptions
	): Task<Void>
	fun startDiscovery(
		serviceId: String,
		endpointDiscoveryCallback: EndpointDiscoveryCallback,
		options: DiscoveryOptions
	): Task<Void>
	fun stopAdvertising()
	fun stopDiscovery()
	fun stopAllEndpoints()
}

internal class NearbyMeshTransport(
	private val connectionsClient: ConnectionsClient
) : MeshTransport
{
	override fun sendPayload(endpointId: String, payload: Payload): Task<Void> =
		connectionsClient.sendPayload(endpointId, payload)

	override fun disconnectFromEndpoint(endpointId: String)
	{
		connectionsClient.disconnectFromEndpoint(endpointId)
	}

	override fun acceptConnection(endpointId: String, payloadCallback: PayloadCallback): Task<Void> =
		connectionsClient.acceptConnection(endpointId, payloadCallback)

	override fun rejectConnection(endpointId: String): Task<Void> =
		connectionsClient.rejectConnection(endpointId)

	override fun requestConnection(
		name: String,
		endpointId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback
	): Task<Void> = connectionsClient.requestConnection(name, endpointId, connectionLifecycleCallback)

	override fun startAdvertising(
		name: String,
		serviceId: String,
		connectionLifecycleCallback: ConnectionLifecycleCallback,
		options: AdvertisingOptions
	): Task<Void> = connectionsClient.startAdvertising(name, serviceId, connectionLifecycleCallback, options)

	override fun startDiscovery(
		serviceId: String,
		endpointDiscoveryCallback: EndpointDiscoveryCallback,
		options: DiscoveryOptions
	): Task<Void> = connectionsClient.startDiscovery(serviceId, endpointDiscoveryCallback, options)

	override fun stopAdvertising()
	{
		connectionsClient.stopAdvertising()
	}

	override fun stopDiscovery()
	{
		connectionsClient.stopDiscovery()
	}

	override fun stopAllEndpoints()
	{
		connectionsClient.stopAllEndpoints()
	}
}

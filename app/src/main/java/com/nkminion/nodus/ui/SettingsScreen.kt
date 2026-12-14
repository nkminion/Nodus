package com.nkminion.nodus.ui

import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardColors
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults.topAppBarColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.nkminion.nodus.R
import com.nkminion.nodus.logging.DiagnosticLogger
import com.nkminion.nodus.ui.theme.NodusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsScreenContent(
	displayName: String,
	onBackClick: () -> Unit
) {
	val context = LocalContext.current
	val coroutineScope = rememberCoroutineScope()
	val (versionName, versionCode) = remember(context) { DiagnosticLogger.getAppVersion(context) }
	var logSizeBytes by remember { mutableLongStateOf(0L) }
	var isWorking by remember { mutableStateOf(false) }

	LaunchedEffect(context) {
		logSizeBytes = withContext(Dispatchers.IO) {
			DiagnosticLogger.init(context)
			DiagnosticLogger.getLogFileSizeBytes()
		}
	}

	Scaffold(
		topBar = {
			TopAppBar(
				colors = topAppBarColors(
					containerColor = MaterialTheme.colorScheme.primaryContainer,
					titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer,
				),
				navigationIcon = {
					IconButton(onClick = onBackClick) {
						Icon(
							painter = painterResource(id = R.drawable.arrow_back_48px),
							contentDescription = "Go Back",
							tint = MaterialTheme.colorScheme.onPrimaryContainer
						)
					}
				},
				title = {
					Text(
						text = "Settings & Profile",
						style = MaterialTheme.typography.titleLarge
					)
				}
			)
		}
	) { innerPadding ->
		Column(
			modifier = Modifier
				.padding(innerPadding)
				.fillMaxSize()
				.padding(16.dp),
			verticalArrangement = Arrangement.spacedBy(16.dp)
		) {
			Card(
				modifier = Modifier.fillMaxWidth(),
				colors = CardColors(
					containerColor = MaterialTheme.colorScheme.primaryContainer,
					contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
					disabledContainerColor = MaterialTheme.colorScheme.onSurfaceVariant,
					disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
				),
				shape = RectangleShape
			) {
				Column(
					modifier = Modifier
						.fillMaxWidth()
						.padding(16.dp),
					verticalArrangement = Arrangement.spacedBy(6.dp)
				) {
					Text(
						text = "Profile",
						style = MaterialTheme.typography.titleMedium,
						color = MaterialTheme.colorScheme.onSurface
					)
					Text(
						text = "Display Name: $displayName",
						style = MaterialTheme.typography.bodyLarge,
						color = MaterialTheme.colorScheme.onSurface
					)
					Text(
						text = "App Version: $versionName ($versionCode)",
						style = MaterialTheme.typography.bodySmall,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
				}
			}

			Card(
				modifier = Modifier.fillMaxWidth(),
				colors = CardColors(
					containerColor = MaterialTheme.colorScheme.primaryContainer,
					contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
					disabledContainerColor = MaterialTheme.colorScheme.onSurfaceVariant,
					disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant
				),
				shape = RectangleShape
			) {
				Column(
					modifier = Modifier
						.fillMaxWidth()
						.padding(16.dp),
					verticalArrangement = Arrangement.spacedBy(10.dp)
				) {
					Text(
						text = "Diagnostics",
						style = MaterialTheme.typography.titleMedium,
						color = MaterialTheme.colorScheme.onSurface
					)
					Text(
						text = "Stores lifecycle events, disconnects, and error traces for up to 24 hours (max 256 KB). Messages, keys, display names, and full UUIDs are never logged.",
						style = MaterialTheme.typography.bodySmall,
						color = MaterialTheme.colorScheme.onSurfaceVariant
					)
					val logStatusText = if (logSizeBytes > 0L) {
						"Current log size: ${Formatter.formatShortFileSize(context, logSizeBytes)}"
					} else {
						"No diagnostic logs recorded yet"
					}
					Text(
						text = logStatusText,
						style = MaterialTheme.typography.bodyMedium,
						color = MaterialTheme.colorScheme.onSurface
					)
					Spacer(modifier = Modifier.height(4.dp))
					Button(
						onClick = {
							if (isWorking) return@Button
							isWorking = true
							coroutineScope.launch {
								try {
									val chooser = withContext(Dispatchers.IO) {
										DiagnosticLogger.init(context)
										DiagnosticLogger.createShareLogsIntent(context)
									}
									logSizeBytes = withContext(Dispatchers.IO) {
										DiagnosticLogger.getLogFileSizeBytes()
									}
									DiagnosticLogger.launchShareChooser(context, chooser)
								} finally {
									isWorking = false
								}
							}
						},
						enabled = !isWorking,
						modifier = Modifier.fillMaxWidth(),
						colors = ButtonDefaults.buttonColors(
							containerColor = MaterialTheme.colorScheme.primary,
							contentColor = MaterialTheme.colorScheme.onPrimary
						)
					) {
						Text("Share Error Logs")
					}
					OutlinedButton(
						onClick = {
							if (isWorking) return@OutlinedButton
							isWorking = true
							coroutineScope.launch {
								try {
									withContext(Dispatchers.IO) {
										DiagnosticLogger.clearLogs()
									}
									logSizeBytes = 0L
									Toast.makeText(
										context,
										"Diagnostic logs cleared",
										Toast.LENGTH_SHORT
									).show()
								} finally {
									isWorking = false
								}
							}
						},
						enabled = !isWorking,
						modifier = Modifier.fillMaxWidth(),
						border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
					) {
						Text("Clear Logs")
					}
				}
			}
		}
	}
}

@Preview(showBackground = true)
@Composable
fun SettingsScreenPreview() {
	NodusTheme(dynamicColor = false) {
		SettingsScreenContent(
			displayName = "nkminion",
			onBackClick = {}
		)
	}
}

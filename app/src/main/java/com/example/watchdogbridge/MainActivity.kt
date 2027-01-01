package com.example.watchdogbridge

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import androidx.work.Data
import androidx.work.WorkManager
import com.example.watchdogbridge.data.HealthConnectRepository
import com.example.watchdogbridge.data.PreferencesRepository
import com.example.watchdogbridge.data.SyncStatus
import com.example.watchdogbridge.data.activity.ActivityContract
import com.example.watchdogbridge.data.activity.ActivityPermissions
import com.example.watchdogbridge.data.activity.ActivityRecovery
import com.example.watchdogbridge.data.local.ActivityExcludedPackage
import com.example.watchdogbridge.data.local.AppDatabase
import com.example.watchdogbridge.ui.theme.WatchdogBridgeTheme
import com.example.watchdogbridge.update.UpdateInfo
import com.example.watchdogbridge.update.UpdateManager
import com.example.watchdogbridge.worker.WorkerUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate

class MainActivity : ComponentActivity() {
    private val health by lazy { HealthConnectRepository(applicationContext) }
    private val prefs by lazy { PreferencesRepository(applicationContext) }
    private var status by mutableStateOf("Historical sync runs every 6 hours")
    private var exportStatus by mutableStateOf("")
    private var comparisonStatus by mutableStateOf("")
    private var activityStatus by mutableStateOf("")
    private var activityUsageAccess by mutableStateOf("")
    private var installedVersion by mutableStateOf("")
    private var availableUpdate by mutableStateOf<UpdateInfo?>(null)
    private var updateStatus by mutableStateOf("")
    private var updateBusy by mutableStateOf(false)
    private val permissions = registerForActivityResult(PermissionController.createRequestPermissionResultContract()) {
        status = "Permission selection saved"
    }
    private val notificationPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        status = SyncStatus.initialStatus(prefs.isHc2Configured())
        exportStatus = prefs.exportStatusLine()
        comparisonStatus = prefs.comparisonStatusLine()
        activityStatus = prefs.activityStatusLine()
        activityUsageAccess = ActivityPermissions.usageAccessLabel(applicationContext)
        installedVersion = UpdateManager.installedVersionLabel(applicationContext)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        UpdateManager.storedUpdate(applicationContext)
            ?.takeIf { UpdateManager.isUpdateAvailable(applicationContext, it) }
            ?.let { availableUpdate = it; updateStatus = "Update available: ${it.versionName}" }
        checkForUpdates(manual = false)
        setContent {
            var lookback by remember { mutableStateOf(prefs.getLookbackDays().toString()) }
            var key by remember { mutableStateOf(prefs.getApiKey()) }
            var v2key by remember { mutableStateOf(prefs.getV2ApiKey()) }
            var exportEnabled by remember { mutableStateOf(prefs.isExportEnabled()) }
            var activityEnabled by remember { mutableStateOf(prefs.isActivityCollectionEnabled()) }
            var activityKey by remember { mutableStateOf(prefs.getActivityApiKey()) }
            var excludedPackages by remember { mutableStateOf(listOf<String>()) }
            var exclusionInput by remember { mutableStateOf("") }
            LaunchedEffect(Unit) {
                excludedPackages = withContext(Dispatchers.IO) {
                    runCatching {
                        AppDatabase.getDatabase(applicationContext).activityDao().exclusions().map { it.packageName }
                    }.getOrDefault(emptyList())
                }
            }
            var start by remember { mutableStateOf(LocalDate.now().minusDays(6).toString()) }
            var end by remember { mutableStateOf(LocalDate.now().toString()) }
            WatchdogBridgeTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(Modifier.padding(20.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Text("WatchdogBridge", style = MaterialTheme.typography.headlineMedium)
                        Text("One historical Health Connect sync. Original record times are preserved.")
                        Text(status)
                        Button(onClick = { lifecycleScope.launch { permissions.launch(health.getPermissions()) } }) { Text("Health Connect Permissions") }
                        OutlinedTextField(value = lookback, onValueChange = { lookback = it }, label = { Text("Lookback days (1–30, includes today)") })
                        OutlinedTextField(value = key, onValueChange = { key = it }, label = { Text("API key (legacy, preserved; unused)") }, visualTransformation = PasswordVisualTransformation())
                        OutlinedTextField(value = v2key, onValueChange = { v2key = it }, label = { Text("hc/2 sync credential") }, visualTransformation = PasswordVisualTransformation())
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Switch(
                                checked = exportEnabled,
                                onCheckedChange = { checked ->
                                    exportEnabled = checked
                                    prefs.setExportEnabled(checked)
                                    exportStatus = prefs.exportStatusLine()
                                    comparisonStatus = prefs.comparisonStatusLine()
                                    status = if (checked) "Meal export to Health Connect enabled" else "Meal export disabled"
                                },
                            )
                            Text("Export meals to Health Connect (off by default)")
                        }
                        if (exportStatus.isNotBlank()) Text(exportStatus, style = MaterialTheme.typography.bodySmall)
                        if (comparisonStatus.isNotBlank()) Text(comparisonStatus, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            val days = lookback.toIntOrNull()
                            if (days == null || days !in 1..30) status = "Choose 1–30 lookback days"
                            else {
                                prefs.setLookbackDays(days)
                                prefs.setApiKey(key)
                                prefs.setV2ApiKey(v2key)
                                WorkerUtil.scheduleWorkers(applicationContext)
                                status = if (prefs.isHc2Configured()) "Settings saved" else SyncStatus.MISSING_HC2_KEY
                            }
                        }) { Text("Save Settings") }
                        Button(onClick = { enqueue(Data.EMPTY) }) { Text("Sync History Now") }
                        Button(onClick = { showStatus() }) { Text("Check Sync Status") }
                        HorizontalDivider()
                        Text("Custom Historical Backfill", style = MaterialTheme.typography.titleMedium)
                        OutlinedTextField(value = start, onValueChange = { start = it }, label = { Text("Start YYYY-MM-DD") })
                        OutlinedTextField(value = end, onValueChange = { end = it }, label = { Text("End YYYY-MM-DD") })
                        Button(onClick = {
                            try {
                                val first = LocalDate.parse(start)
                                val last = LocalDate.parse(end)
                                require(first <= last && last <= LocalDate.now())
                                enqueue(Data.Builder().putString("start_date", start).putString("end_date", end).build())
                            } catch (_: Exception) { status = "Enter a valid date range ending today or earlier" }
                        }) { Text("Sync Date Range") }
                        HorizontalDivider()
                        Text("Android Activity History", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Off by default (owner consent). Collects only package/component names, event type, timestamps and Android app totals — never titles, text, URLs, notifications or content. No Accessibility access is used.",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Switch(
                                checked = activityEnabled,
                                onCheckedChange = { checked ->
                                    activityEnabled = checked
                                    prefs.setActivityCollectionEnabled(checked)
                                    activityStatus = prefs.activityStatusLine()
                                    status = if (checked) {
                                        "Android activity history enabled (requires Usage Access)"
                                    } else {
                                        "Android activity history disabled"
                                    }
                                    WorkerUtil.scheduleActivityCollection(applicationContext)
                                },
                            )
                            Text("Collect Android activity history (opt-in)")
                        }
                        Text(activityUsageAccess, style = MaterialTheme.typography.bodySmall)
                        Button(onClick = {
                            runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
                        }) { Text("Usage Access Settings") }
                        OutlinedTextField(
                            value = activityKey,
                            onValueChange = { activityKey = it },
                            label = { Text("Device activity ingestion key (separate credential)") },
                            visualTransformation = PasswordVisualTransformation(),
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                value = exclusionInput,
                                onValueChange = { exclusionInput = it },
                                label = { Text("Exclude package (e.g. com.example.app)") },
                                modifier = Modifier.weight(1f),
                            )
                            Button(onClick = {
                                val packageName = ActivityContract.normalizeApp(exclusionInput)
                                if (packageName == null) {
                                    activityStatus = "Invalid package name"
                                } else {
                                    lifecycleScope.launch {
                                        val saved = withContext(Dispatchers.IO) {
                                            runCatching {
                                                AppDatabase.getDatabase(applicationContext).activityDao()
                                                    .putExclusion(ActivityExcludedPackage(packageName, System.currentTimeMillis()))
                                            }
                                        }
                                        if (saved.isSuccess) {
                                            exclusionInput = ""
                                            excludedPackages = withContext(Dispatchers.IO) {
                                                runCatching {
                                                    AppDatabase.getDatabase(applicationContext).activityDao()
                                                        .exclusions().map { it.packageName }
                                                }.getOrDefault(emptyList())
                                            }
                                            activityStatus = "Excluded $packageName"
                                        } else {
                                            activityStatus = "Could not save exclusion"
                                        }
                                    }
                                }
                            }) { Text("Add") }
                        }
                        excludedPackages.forEach { packageName ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(packageName, style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = {
                                    lifecycleScope.launch {
                                        excludedPackages = withContext(Dispatchers.IO) {
                                            runCatching {
                                                val dao = AppDatabase.getDatabase(applicationContext).activityDao()
                                                dao.deleteExclusion(packageName)
                                                dao.exclusions().map { it.packageName }
                                            }.getOrDefault(emptyList())
                                        }
                                    }
                                }) { Text("Remove") }
                            }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                prefs.setActivityApiKey(activityKey)
                                WorkerUtil.scheduleActivityCollection(applicationContext)
                                activityStatus = prefs.activityStatusLine()
                                status = if (prefs.getActivityApiKey().isBlank()) {
                                    "Enter the device activity ingestion key"
                                } else {
                                    "Activity settings saved"
                                }
                            }) { Text("Save Activity Settings") }
                            Button(onClick = {
                                prefs.setActivityApiKey(activityKey)
                                if (!prefs.isActivityCollectionEnabled()) {
                                    activityStatus = "Turn on Android activity history first"
                                } else if (prefs.getActivityApiKey().isBlank()) {
                                    activityStatus = "Enter the device activity ingestion key first"
                                } else {
                                    lifecycleScope.launch {
                                        WorkerUtil.enqueueActivityNow(applicationContext)
                                        activityStatus = "Activity collection queued"
                                    }
                                }
                            }) { Text("Collect now") }
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = {
                                lifecycleScope.launch {
                                    val reset = withContext(Dispatchers.IO) {
                                        runCatching {
                                            ActivityRecovery.retryStalled(
                                                applicationContext,
                                                AppDatabase.getDatabase(applicationContext),
                                            )
                                        }
                                    }
                                    reset.onSuccess { ok ->
                                        if (ok) {
                                            activityStatus = "Stalled batches queued for immediate retry"
                                            WorkerUtil.scheduleActivityCollection(applicationContext)
                                        } else {
                                            activityStatus = "Could not reset stalled batches"
                                        }
                                    }.onFailure { activityStatus = "Could not reset stalled batches" }
                                }
                            }) { Text("Retry Stalled Batches") }
                        }
                        if (activityStatus.isNotBlank()) Text(activityStatus, style = MaterialTheme.typography.bodySmall)
                        HorizontalDivider()
                        Text("App Updates", style = MaterialTheme.typography.titleMedium)
                        Text("Installed: $installedVersion")
                        availableUpdate?.let { info ->
                            Text("Available: ${info.versionName} (${info.versionCode})")
                            if (info.notes.isNotBlank()) Text(info.notes, style = MaterialTheme.typography.bodySmall)
                        }
                        if (updateStatus.isNotBlank()) Text(updateStatus)
                        Button(onClick = { checkForUpdates(manual = true) }, enabled = !updateBusy) { Text("Check for Updates") }
                        if (availableUpdate != null) {
                            Button(onClick = { downloadAndInstallUpdate() }, enabled = !updateBusy) { Text("Download & Install Update") }
                        }
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Usage Access can change while the owner is in system settings; refresh the label/status.
        activityUsageAccess = ActivityPermissions.usageAccessLabel(applicationContext)
        activityStatus = prefs.activityStatusLine()
        exportStatus = prefs.exportStatusLine()
        comparisonStatus = prefs.comparisonStatusLine()
    }

    private fun checkForUpdates(manual: Boolean) {
        if (updateBusy) return
        updateBusy = true
        if (manual) updateStatus = "Checking for updates…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.checkAndStore(applicationContext, notifyIfNewer = true) }
            }
            updateBusy = false
            result.onSuccess { info ->
                if (info != null && UpdateManager.isUpdateAvailable(applicationContext, info)) {
                    availableUpdate = info
                    updateStatus = "Update available: ${info.versionName}"
                } else {
                    availableUpdate = null
                    updateStatus = if (manual) "Up to date: ${UpdateManager.installedVersionLabel(applicationContext)}" else ""
                }
            }.onFailure { e ->
                if (manual) updateStatus = "Update check failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun downloadAndInstallUpdate() {
        val info = availableUpdate ?: return
        if (updateBusy) return
        updateBusy = true
        updateStatus = "Downloading ${info.versionName}…"
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { UpdateManager.downloadAndVerify(applicationContext, info) }
            }
            updateBusy = false
            result.onSuccess { file ->
                if (!UpdateManager.canRequestPackageInstalls(applicationContext)) {
                    updateStatus = "Allow installs from this app, then tap Download & Install again"
                    UpdateManager.openInstallPermissionSettings(applicationContext)
                } else if (UpdateManager.installApk(applicationContext, file)) {
                    updateStatus = "Verified ${info.versionName} — installer opened; confirm to install"
                } else {
                    updateStatus = "Could not open Android's installer"
                }
            }.onFailure { e ->
                updateStatus = "Update failed: ${e.message ?: e.javaClass.simpleName}"
            }
        }
    }

    private fun enqueue(data: Data) {
        lifecycleScope.launch {
            if (!prefs.isHc2Configured()) { status = SyncStatus.MISSING_HC2_KEY; return@launch }
            val id = WorkerUtil.enqueueManual(applicationContext, data)
            WorkManager.getInstance(applicationContext).getWorkInfoByIdLiveData(id).observe(this@MainActivity) {
                if (it != null) status = "Historical sync: ${it.state}"
            }
        }
    }

    private fun showStatus() {
        lifecycleScope.launch {
            val infos = withContext(Dispatchers.IO) {
                WorkManager.getInstance(applicationContext).getWorkInfosForUniqueWork(WorkerUtil.PERIODIC_NAME).get()
            }
            val active = infos.firstOrNull { !it.state.isFinished }
            exportStatus = prefs.exportStatusLine()
            comparisonStatus = prefs.comparisonStatusLine()
            status = "Historical worker: ${active?.state ?: "Not scheduled"}\nLookback: ${prefs.getLookbackDays()} days\nTransport: ${SyncStatus.transport(prefs.isHc2Configured())}\nLast successful sync: ${prefs.getLastSyncRun().takeIf { it > 0 }?.let { java.time.Instant.ofEpochMilli(it) } ?: "Never"}"
        }
    }
}

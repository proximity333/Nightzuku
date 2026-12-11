package moe.shizuku.manager.tile

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.R
import moe.shizuku.manager.control.ControlProtocol
import moe.shizuku.manager.control.NightzukuControlRuntime
import moe.shizuku.manager.starter.StarterActivity
import moe.shizuku.manager.utils.EnvironmentUtils
import rikka.shizuku.Shizuku

/**
 * Quick Settings tile that toggles the Nightzuku server.
 *
 * - Single tap: starts the server when it is stopped, stops it when it is running.
 * - Long press: opens the app. This is handled by SystemUI, which resolves
 *   [TileService.ACTION_QS_TILE_PREFERENCES] inside this package; the filter is declared on
 *   `MainActivity` in the manifest.
 *
 * Tile colours are owned by SystemUI. A tile can only expose [Tile.STATE_ACTIVE] /
 * [Tile.STATE_INACTIVE], which SystemUI renders with its active (dark) and inactive (light) shade
 * colours, so the running state is mapped to `STATE_ACTIVE` and the stopped state to
 * `STATE_INACTIVE`.
 *
 * Start/stop reuses [NightzukuControlRuntime], so the tile behaves exactly like the automation
 * control plane (root/ADB resolution, `JobScheduler` fallback, intentional-stop marking so
 * NightDog does not auto-revive a server the user stopped).
 */
class ShizukuTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var pollJob: Job? = null

    @Volatile
    private var lastRunning: Boolean? = null

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshTile() }

    private val binderDeadListener = Shizuku.OnBinderDeadListener { refreshTile() }

    override fun onStartListening() {
        super.onStartListening()
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        refreshTile(force = true)
    }

    override fun onStopListening() {
        pollJob?.cancel()
        pollJob = null
        unregisterBinderListeners()
        super.onStopListening()
    }

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTile(force = true)
    }

    override fun onDestroy() {
        pollJob?.cancel()
        pollJob = null
        unregisterBinderListeners()
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        if (isLocked && isSecure) {
            // The tile can be tapped on a secure lock screen; run the toggle once the user unlocks.
            unlockAndRun { toggle() }
        } else {
            toggle()
        }
    }

    private fun toggle() {
        val running = isServerRunning()
        if (running) {
            val stopped = runCatching {
                NightzukuControlRuntime.stopServer(pauseNightDog = false)
            }.getOrDefault(false)
            Log.i(TAG, "Tile requested stop (accepted=$stopped)")
        } else {
            val launched = runCatching {
                NightzukuControlRuntime.startServer(applicationContext, ControlProtocol.MODE_AUTO)
            }.getOrDefault(false)
            Log.i(TAG, "Tile requested start (accepted=$launched)")
            if (!launched) {
                refreshTile(force = true)
                openStarter()
                return
            }
        }
        refreshTile(force = true)
        startPolling()
    }

    /**
     * Starting the server is asynchronous (root shell, ADB handshake, wireless debugging discovery),
     * so poll for a while after a click to keep the tile in sync even when the binder listeners
     * are not registered (for example after [onStopListening]).
     */
    private fun startPolling() {
        pollJob?.cancel()
        pollJob = scope.launch {
            repeat(POLL_ATTEMPTS) {
                delay(POLL_INTERVAL_MS)
                refreshTile()
            }
        }
    }

    private fun refreshTile(force: Boolean = false) {
        val tile = runCatching { qsTile }.getOrNull() ?: return
        val running = isServerRunning()
        if (!force && lastRunning == running) return
        lastRunning = running

        tile.label = getString(R.string.app_name)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.stateDescription = getString(
            if (running) R.string.tile_state_running else R.string.tile_state_stopped
        )
        runCatching { tile.updateTile() }
            .onFailure { Log.w(TAG, "Failed to update tile", it) }
    }

    private fun isServerRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    private fun unregisterBinderListeners() {
        runCatching { Shizuku.removeBinderReceivedListener(binderReceivedListener) }
        runCatching { Shizuku.removeBinderDeadListener(binderDeadListener) }
    }

    /**
     * Start could not be initiated (background foreground-service start refused, no usable
     * root/ADB channel, ...). Hand over to the starter screen so the user can start manually and
     * see the actual error.
     */
    private fun openStarter() {
        val intent = Intent(this, StarterActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            putExtra(StarterActivity.EXTRA_IS_ROOT, runCatching { EnvironmentUtils.isRooted() }.getOrDefault(false))
        }
        val launched = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val pendingIntent = PendingIntent.getActivity(
                    this,
                    0,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pendingIntent)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
        }.isSuccess
        if (!launched) {
            runCatching { startActivity(intent) }
                .onFailure { Log.w(TAG, "Failed to open starter from tile", it) }
        }
    }

    private companion object {
        private const val TAG = AppConstants.TAG

        private const val POLL_ATTEMPTS = 30
        private const val POLL_INTERVAL_MS = 1_000L
    }
}

// Modified 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride): launch-time ride recovery, RideService start/stop and the ride-state broadcast. See FORK.md.
package dev.digitalducktape.openride

import android.app.Application
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dev.digitalducktape.openride.core.telemetry.AppOpenReporter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import dev.digitalducktape.openride.core.ride.RideRecovery
import dev.digitalducktape.openride.core.ride.RideService
import dev.digitalducktape.openride.core.ride.RideStateBroadcaster
import dev.digitalducktape.openride.core.ride.RideSessionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

/**
 * Owns the process-wide [AppContainer], so every activity shares one database, one sensor
 * binding and one ride session. [MainActivity] used to construct the container itself; the
 * mini-games host ([dev.digitalducktape.openride.games.GameHostActivity], #32) is a second
 * activity and must see the same ride and sensors.
 *
 * Unit tests run under a plain [Application] (see `src/test/resources/robolectric.properties`)
 * so this startup never runs inside Robolectric.
 */
class OpenRideApplication : Application() {
    val appContainer: AppContainer by lazy { AppContainer(applicationContext) }

    /** Process-lifetime scope for launch work that used to hang off MainActivity's lifecycle. */
    private val applicationScope: CoroutineScope = MainScope()

    override fun onCreate() {
        super.onCreate()

        // Rolling automatic backup + silent restore-on-empty (see AutoBackupManager) so an
        // app update or reinstall never silently loses profiles and ride history. Once per
        // process: the process can also be (re)started straight into the games host.
        appContainer.autoBackupManager.start()

        // A ride the previous process never stopped (killed while another app was in front, a crash,
        // a reboot) is saved from its checkpoint before anything else can start a new one.
        applicationScope.launch {
            RideRecovery.recover(appContainer.rideCheckpointStore, appContainer.rideRepository)
        }

        // Keep the process at foreground priority while a ride is Active or Paused, so Android doesn't
        // reclaim it (and the ride) while the rider watches Plex or plays a game on top.
        applicationScope.launch {
            appContainer.rideSessionManager.state
                .map { it == RideSessionState.Active || it == RideSessionState.Paused }
                .distinctUntilChanged()
                .collect { riding -> if (riding) RideService.start(this@OpenRideApplication) else RideService.stop(this@OpenRideApplication) }
        }

        // Lets a launcher/app switcher on the bike show "Back to ride" while one is recording (no rider identity sent).
        RideStateBroadcaster(
            context = this,
            state = appContainer.rideSessionManager.state,
            elapsedSec = appContainer.rideSessionManager.elapsedSec,
            metrics = appContainer.bikeDataSource.metrics,
            scope = applicationScope,
        ).start()

        // PRD #22/T22: best-effort check for a newer GitHub release on launch. Silent on any
        // failure; if one is found the Home screen shows a dismissible banner. Never installs.
        applicationScope.launch {
            appContainer.refreshUpdateAvailability(
                BuildConfig.VERSION_CODE,
                BuildConfig.UPDATE_APK_ASSET_INFIX,
            )
        }

        // PRD P1-4, T17: eagerly construct (the container property is `by lazy`) so the
        // heart-rate manager starts observing the active profile's paired strap from launch,
        // rather than only whenever a screen happens to reference it first.
        appContainer.heartRateManager

        // #85: app_open once per process on the first foreground with consent (the process can
        // start in the games host, so this is not MainActivity's job).
        val appOpenReporter = AppOpenReporter(
            telemetry = appContainer.telemetry,
            consent = appContainer.telemetryConsent,
            profileCount = { appContainer.profileRepository.observeProfiles().first().size },
            scope = applicationScope,
        )
        appOpenReporter.start()
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) = appOpenReporter.onForeground()
        })
    }
}

/** The process-wide [AppContainer], from any context whose application is [OpenRideApplication]. */
val android.content.Context.appContainer: AppContainer
    get() = (applicationContext as OpenRideApplication).appContainer

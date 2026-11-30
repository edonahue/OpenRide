# About this fork

This is a fork of [digitalducktape/OpenRide](https://github.com/digitalducktape/OpenRide) (Apache License 2.0).
All original copyright and licence terms apply; `LICENSE`, `NOTICE` and `THIRD_PARTY_NOTICES.md` are unchanged.
Files changed or added here carry a one-line notice at the top, as the licence's section 4(b) asks.

## Branch `hybrid/background-ride`: a ride survives other apps and process death
On the bike's 2 GB tablet, a rider may open Plex, a game or another app mid-ride. OpenRide keeps timing in the
background, but its process then sits in Android's cached tier, the first to be reclaimed under memory pressure,
and every sample lives only in memory until **End ride**. A reclaim, crash or reboot loses the whole ride.
This addresses upstream issue #100's "Background Workout Recording" part.

- **`RideService`** (`core/ride/RideService.kt`): a foreground service that exists only while a ride is Active or
  Paused ("Ride in progress" notification; tap returns to the app). It does no work itself; it keeps the process at
  foreground priority. `specialUse` type with a subtype description; `START_NOT_STICKY`.
- **Crash-safe checkpoints** (`core/ride/RideCheckpoint.kt`): one directory per ride under `files/ride-checkpoint/`
  (synced temp-and-rename metadata, an append-only synced CSV every 10 s and on pause). Starting a new ride never
  touches an earlier checkpoint. Torn lines are skipped and the next append starts a fresh line. A write failure
  never interrupts the ride, but shows a one-line notice (`RideProtection`), and the missed samples are written once
  storage recovers.
- **Interrupted rides** (`InterruptedRides`, `InterruptedRideDialog`): nothing is saved or deleted without a
  decision. On the rider picker or the tabs, a dialog names the ride's rider and offers **Resume ride** (within
  10 minutes; comes back paused; not for games visits), **Save**, **Discard** (with a confirmation) or **Decide later**.
  Only checkpoints that can never become a ride (empty, already saved, rider deleted) are removed automatically.
- **No schema change:** the ride's opaque session id lives in the checkpoint, so the database stays identical to
  upstream's.
- **Thread safety:** the ticker runs on a background dispatcher while the controls run on the main thread; all ride
  state is behind one lock. **End ride** can't save twice, and a failed save keeps the ride paused for a retry.
- **Screen off:** `RideService` holds a partial wake lock while recording (10 minutes while auto-paused), and elapsed
  time follows `SystemClock.elapsedRealtime`. If the ticker ever stalls, the samples have a gap and the duration
  stays truthful.

No schema change, no new dependency, no behaviour change for a ride that is never interrupted.

## Build property `openride.updateInfix`
`./gradlew :app:assembleDebugReal -Popenride.updateInfix=hybrid` makes the in-app updater look for a release asset
named `openride-hybrid-*.apk`, which upstream never publishes. So a fork install, signed with a different key, is
never offered an upstream APK it couldn't install. The default stays `real`, so upstream builds are unchanged.

## Ride-state broadcast, API 2 (for a bike launcher or app switcher)
`RideStateBroadcaster` sends `dev.digitalducktape.openride.action.RIDE_STATE` on every state change, every 5 s while a
ride is Active or Paused, and in reply to `…action.REQUEST_RIDE_STATE`. Extras: `apiVersion` (2), `state`
(`idle`|`active`|`paused`|`finished`), `sessionId` (opaque), `elapsedSec`, `powerW`, `cadenceRpm`, `recoverable`
(interrupted rides waiting). **No rider identity.** Build with `-Popenride.companionPackage=<package>` to send it to
that app only; the default is implicit. Broadcasts aren't authenticated, so receivers should treat them as display
hints. Only receivers registered at runtime get it.

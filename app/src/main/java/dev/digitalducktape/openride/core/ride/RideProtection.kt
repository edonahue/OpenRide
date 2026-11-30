// Added 2026-11-30 in the edonahue/OpenRide fork (branch hybrid/background-ride). Licensed under the Apache License 2.0,
// like the rest of OpenRide. See FORK.md.
package dev.digitalducktape.openride.core.ride

/** How safe the ride in progress is. Anything but [OK] gets a calm one-line notice on the ride screens. */
enum class RideProtection {
    /** The crash checkpoint is up to date. */
    OK,
    /** The checkpoint can't be written (storage trouble): the ride records, but wouldn't survive a crash. */
    UNPROTECTED,
    /** Saving at End ride failed: the ride is kept, paused, for another try. */
    SAVE_FAILED,
}

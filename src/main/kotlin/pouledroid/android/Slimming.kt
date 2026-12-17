package pouledroid.android

import pouledroid.domain.DeviceException

/**
 * Background apps that UI tests don't need, disabled in the light profile's snapshot with
 * `pm disable-user` (reversible, and only for this AVD). Chosen after avdslim's list
 * (github.com/kdbhalala/avdslim, MIT), keeping what an app under test may call: Play Services,
 * WebView, Chrome, the camera, contacts, the dialer, text-to-speech and the keyboard.
 *
 * Package list adapted from avdslim, Copyright (c) 2026 Krunal Bhalala, MIT License.
 */
val SLIM_PACKAGES = listOf(
    // Assistant and on-device intelligence
    "com.google.android.googlequicksearchbox", "com.google.android.as", "com.google.android.as.oss",
    "com.google.android.apps.bard", "com.google.android.settings.intelligence",
    "com.google.android.ondevicepersonalization.services", "com.google.android.federatedcompute",
    // Ads measurement
    "com.google.android.adservices.api", "com.google.mainline.adservices",
    // Consumer apps
    "com.google.android.apps.photos", "com.google.android.youtube", "com.google.android.videos",
    "com.google.android.music", "com.google.android.apps.youtube.music", "com.google.android.apps.maps",
    "com.google.android.gm", "com.google.android.apps.docs", "com.google.android.apps.wellbeing",
    "com.google.android.apps.restore", "com.google.android.projection.gearhead",
    "com.google.android.apps.safetyhub",
    // Telemetry, printing, screensavers, wallpapers
    "com.google.android.feedback", "com.android.traceur", "com.android.printspooler", "com.android.bips",
    "com.google.android.printservice.recommendation", "com.android.dreams.basic", "com.android.dreams.phototable",
    "com.android.wallpaper.livepicker", "com.google.android.apps.wallpaper",
    // Emergency broadcasts and satellite
    "com.google.android.cellbroadcastservice", "com.android.cellbroadcastreceiver",
    "com.google.android.telephony.satellite",
    "com.android.bluetoothmidiservice",
)

/**
 * Fewer cached background processes, Bluetooth adapter off. On API 30 and newer the cached
 * process limit is read from DeviceConfig (the `activity_manager_constants` global setting no
 * longer sets it), and `svc` switches the running adapter off where the `bluetooth_on` setting
 * would only record a state for the next boot. Both hold in the saved snapshot. There is no
 * account sync to turn off: a fresh emulator has no Google account, so nothing syncs until an
 * app signs one in.
 */
const val SLIM_PROCESS_LIMIT = "device_config put activity_manager max_cached_processes 4"
const val SLIM_BLUETOOTH = "svc bluetooth disable"

/**
 * Slims a freshly booted device before its snapshot is saved, and returns the packages it
 * disabled. Packages that the image doesn't have are skipped; a refusal is not an error.
 * A device that cannot list its packages or take the process limit fails the setup, so it
 * can be retried rather than saved as a snapshot that is not slim.
 */
suspend fun slimDevice(adb: Adb): List<String> {
    val installed = adb.shell("pm list packages -e", timeoutSeconds = 60.0).check("pm list packages").text
        .lines().filter { it.startsWith("package:") }.map { it.removePrefix("package:").trim() }.toSet()
    if (installed.isEmpty()) throw DeviceException("pm list packages returned no package")
    val disabled = SLIM_PACKAGES.filter { it in installed }.filter { pkg ->
        adb.shell("pm disable-user --user 0 $pkg", timeoutSeconds = 30.0).text.contains("disabled")
    }
    // Keep the value: without this, a flag sync could later put the default back (API 31+; older ones refuse it).
    adb.shell("device_config set_sync_disabled_for_tests persistent", timeoutSeconds = 30.0)
    adb.shell(SLIM_PROCESS_LIMIT, timeoutSeconds = 30.0).check("device_config put")
    // Best effort: an image without Bluetooth has nothing to switch off.
    adb.shell(SLIM_BLUETOOTH, timeoutSeconds = 30.0)
    // Smaller snapshot: drop the page cache before saving (needs root, which Google APIs images allow).
    adb.shell("su 0 sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches'", timeoutSeconds = 30.0)
    return disabled
}

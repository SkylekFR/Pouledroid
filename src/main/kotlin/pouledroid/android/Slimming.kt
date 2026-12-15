package pouledroid.android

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
 * Fewer cached background processes, Bluetooth radio off. There is no account sync to turn
 * off: a fresh emulator has no Google account, so nothing syncs until an app signs one in.
 */
const val SLIM_SETTINGS =
    "settings put global background_process_limit 4; " +
        "settings put global activity_manager_constants max_cached_processes=4; " +
        "settings put global bluetooth_on 0"

/**
 * Slims a freshly booted device before its snapshot is saved, and returns the packages it
 * disabled. Packages that the image doesn't have are skipped; a refusal is not an error.
 */
suspend fun slimDevice(adb: Adb): List<String> {
    val installed = adb.shell("pm list packages -e", timeoutSeconds = 60.0).text
        .lines().map { it.removePrefix("package:").trim() }.toSet()
    val disabled = SLIM_PACKAGES.filter { it in installed }.filter { pkg ->
        adb.shell("pm disable-user --user 0 $pkg", timeoutSeconds = 30.0).text.contains("disabled")
    }
    adb.shell(SLIM_SETTINGS, timeoutSeconds = 30.0)
    // Smaller snapshot: drop the page cache before saving (needs root, which Google APIs images allow).
    adb.shell("su 0 sh -c 'sync; echo 3 > /proc/sys/vm/drop_caches'", timeoutSeconds = 30.0)
    return disabled
}

package pouledroid

import pouledroid.domain.SetupException

/**
 * The kind of emulator the pool runs, chosen at setup (`pouledroid local --profile light`).
 * Each profile has its own AVD and snapshot, so switching profile keeps the other one on disk.
 */
enum class EmulatorProfile(
    val id: String,
    val summary: String,
    val api: Int,
    val variant: String,
    val memoryMb: Int,
    val avdName: String,
    /** AVD hardware settings (config.ini), on top of the common ones. */
    val hardware: Map<String, String>,
    /** Extra emulator flags. The snapshot is saved and loaded with the same flags. */
    val emulatorArgs: List<String>,
    /** Disable background apps and cap cached processes before the clean snapshot is saved. */
    val slim: Boolean,
    /** Default longest side of the screenshots sent to agents (config `screenshot_max_side`). */
    val screenshotMaxSide: Int,
) {
    STANDARD(
        id = "standard",
        summary = "stock Google APIs image, 1080x2400 screen, 2 GB of guest RAM",
        api = 34,
        variant = "google_apis",
        memoryMb = 2048,
        avdName = "pouledroid-base",
        hardware = mapOf("disk.dataPartition.size" to "6G"),
        emulatorArgs = emptyList(),
        slim = false,
        screenshotMaxSide = 1280, // 1080x2400 is sent as 576x1280
    ),

    /**
     * The same Google APIs image (Play Services, Firebase, WebView keep working), slimmed: a
     * low-RAM device (`-lowram`), 1.5 GB of guest RAM, a 720x1280 screen, and the background
     * apps that tests don't need (assistant, media apps, telemetry...) disabled in the snapshot.
     * More emulators fit on a machine, and smaller screenshots and UI dumps cost agents fewer
     * tokens. The slimming follows avdslim (github.com/kdbhalala/avdslim).
     */
    LIGHT(
        id = "light",
        summary = "slimmed Google APIs image: low-RAM device, 720x1280 screen, 1.5 GB of guest RAM, background apps disabled",
        api = 34,
        variant = "google_apis",
        memoryMb = 1536,
        avdName = "pouledroid-light",
        hardware = mapOf(
            "hw.lcd.width" to "720", "hw.lcd.height" to "1280", "hw.lcd.density" to "320",
            "disk.dataPartition.size" to "4G",
        ),
        emulatorArgs = listOf("-lowram"),
        slim = true,
        // 720x1280 is sent as 540x960: fewer pixels than a standard screenshot (576x1280).
        screenshotMaxSide = 960,
    ),
    ;

    companion object {
        val ids get() = entries.map { it.id }

        fun of(id: String): EmulatorProfile = find(id)
            ?: throw SetupException("unknown profile '$id': use ${ids.joinToString(" or ")}")

        fun find(id: String): EmulatorProfile? = entries.firstOrNull { it.id == id.lowercase() }

        /**
         * The API levels to try for an image, newest first. Automated Test Device images (aosp_atd,
         * google_atd) don't exist for every API level and processor, so they fall back to older ones.
         */
        fun apiCandidates(variant: String, api: Int): List<Int> =
            if (variant.endsWith("_atd")) (api downTo 30).toList() else listOf(api)
    }
}

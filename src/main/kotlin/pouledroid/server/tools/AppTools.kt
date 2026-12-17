package pouledroid.server.tools

import pouledroid.ApkSource
import pouledroid.server.AppContext
import pouledroid.server.ToolRegistry
import pouledroid.server.boolean
import pouledroid.server.integer
import pouledroid.server.string
import pouledroid.server.text

/** Apps, URLs, logs and the shell. */
fun ToolRegistry.appTools(app: AppContext) {
    tool(
        "install_apk",
        """Install an APK from exactly one source: server_path (file on the pouledroid server,
        e.g. a shared build directory), url (http/https download), or base64_data (the APK bytes,
        up to about 3 MB). For a bigger local APK, POST its bytes to the server's /apks endpoint
        (same token) and pass the server_path it returns.""",
        string("lease_id"),
        string("server_path", optional = true),
        string("url", optional = true),
        string("base64_data", optional = true),
        boolean("grant_permissions", default = true),
    ) { args ->
        val source = ApkSource.of(args.stringOrNull("server_path"), args.stringOrNull("url"), args.stringOrNull("base64_data"))!!
        // A download and install can outlast lease_ttl_s: the lease is kept (and owned) until it is over.
        val session = app.sessions.get(args.string("lease_id"))
        text(session.exclusive { app.installer.install(session.device, source, args.bool("grant_permissions")) })
    }

    tool(
        "launch_app",
        """Start an app by package name (its launcher activity), or a specific activity
        ("com.example/.MainActivity" or just ".MainActivity"), and wait until it is in front.""",
        string("lease_id"), string("package"), string("activity", optional = true),
    ) { args ->
        val packageName = args.string("package")
        val activity = args.stringOrNull("activity")
        val step = mapOf("launch" to if (activity != null) mapOf("package" to packageName, "activity" to activity) else packageName)
        app.sessions.get(args.string("lease_id")).perform(step)
        text("launched $packageName")
    }

    tool(
        "stop_app",
        "Force-stop an app; clear_data=True also wipes its data (like a fresh install).",
        string("lease_id"), string("package"), boolean("clear_data", default = false),
    ) { args ->
        val packageName = args.string("package")
        val clear = args.bool("clear_data")
        val step = mapOf("stop" to if (clear) mapOf("package" to packageName, "clear_data" to true) else packageName)
        app.sessions.get(args.string("lease_id")).perform(step)
        text(if (clear) "cleared" else "stopped")
    }

    tool(
        "open_url",
        "Open a URL or deep link (https://..., myapp://...) with an ACTION_VIEW intent.",
        string("lease_id"), string("url"),
    ) { args ->
        app.sessions.get(args.string("lease_id")).perform(mapOf("open_url" to args.string("url")))
        text("opened ${args.string("url")}")
    }

    tool(
        "list_packages", "List installed package names (third-party only by default).",
        string("lease_id"), string("contains", default = ""), boolean("third_party_only", default = true),
    ) { args ->
        val packages = app.sessions.use(args.string("lease_id")) { it.device.packages(args.bool("third_party_only")) }
        text(packages.filter { args.string("contains") in it }.joinToString("\n").ifEmpty { "(none)" })
    }

    tool(
        "logcat",
        """Read the last `lines` lines of logcat. filter: logcat filterspec such as
        "MyTag:D *:S" or "*:E". clear=True empties the buffer after reading.""",
        string("lease_id"), integer("lines", default = 200), string("filter", default = ""), boolean("clear", default = false),
    ) { args ->
        val log = app.sessions.use(args.string("lease_id")) { it.device.logcat(args.int("lines"), args.string("filter"), args.bool("clear")) }
        text(log.takeLast(60_000))
    }

    if (app.config.allowShell) {
        tool(
            "shell", "Run a shell command on the device (adb shell) and return exit code + output.",
            string("lease_id"), string("command"), integer("timeout_seconds", default = 60),
        ) { args ->
            // Recorded as a shell step (with its timeout) when it succeeds.
            val result = app.sessions.get(args.string("lease_id")).shell(args.string("command"), args.int("timeout_seconds").toDouble())
            text("exit=${result.exitCode}\n${result.output.takeLast(60_000)}")
        }
    }
}

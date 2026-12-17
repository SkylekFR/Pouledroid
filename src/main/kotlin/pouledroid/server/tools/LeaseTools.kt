package pouledroid.server.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import pouledroid.domain.PouledroidException
import pouledroid.pool.PoolStatus
import pouledroid.server.AppContext
import pouledroid.server.ToolRegistry
import pouledroid.server.boolean
import pouledroid.server.integer
import pouledroid.server.json
import pouledroid.server.string
import pouledroid.server.text

/** Getting and giving back devices. */
fun ToolRegistry.leaseTools(app: AppContext) {
    tool(
        "acquire_device",
        """Lease a dedicated Android emulator from the pool. Boots one if capacity allows,
        otherwise waits up to wait_seconds for another agent to release one. label: free text
        identifying you (e.g. "agent-3 login tests"), shown in pool_status. Returns lease_id,
        which every other tool needs.""",
        string("label", default = ""),
        integer("wait_seconds", default = 180),
    ) { args ->
        acquireDevice(app, args.string("label"), args.int("wait_seconds").toDouble())
    }

    tool(
        "release_device",
        """Give the emulator back to the pool. reset=true restores the clean snapshot before the
        next agent gets it; the default comes from the server's reset_on_release setting.""",
        string("lease_id"),
        boolean("reset", default = app.config.resetOnRelease),
    ) { args ->
        val discarded = app.sessions.close(args.string("lease_id"), args.bool("reset"))
        text("released" + if (discarded) " (an unsaved recording on this lease was discarded)" else "")
    }

    tool("renew_lease", "Keep a lease alive during a long pause. Any tool call on the lease also renews it.", string("lease_id")) { args ->
        app.sessions.get(args.string("lease_id"))
        text("renewed for ${app.config.leaseTtlSeconds}s")
    }

    tool("pool_status", "Show pool capacity, running emulators, who holds them and how many agents wait.") {
        json(Json.encodeToJsonElement(PoolStatus.serializer(), app.pool.status()))
    }
}

internal suspend fun acquireDevice(app: AppContext, label: String, waitSeconds: Double): pouledroid.server.Reply {
    val session = app.sessions.open(label, waitSeconds)
    try {
        val device = session.device
        // Extra information only; null if the device cannot tell (or the lease ended meanwhile).
        val details = try {
            session.keepAlive {
                val size = device.screenSize()
                "${size.width}x${size.height}" to device.androidVersion()
            }
        } catch (e: PouledroidException) {
            null
        }
        return json(
            buildJsonObject {
                put("lease_id", session.leaseId)
                put("serial", device.serial)
                details?.let { (screen, sdk) ->
                    put("screen", screen)
                    put("android_sdk", sdk)
                }
                put("lease_ttl_seconds", app.config.leaseTtlSeconds)
                put("note", "Call release_device(lease_id) when done.")
            },
        )
    } catch (cancelled: CancellationException) {
        try {
            withContext(NonCancellable) {
                app.sessions.close(session.leaseId, reset = true)
            }
        } catch (cleanupFailure: Exception) {
            cancelled.addSuppressed(cleanupFailure)
        }
        throw cancelled
    }
}

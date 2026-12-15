package pouledroid.server

import pouledroid.ApkInstaller
import pouledroid.ApkUploads
import pouledroid.Config
import pouledroid.SessionManager
import pouledroid.journeys.JourneyStore
import pouledroid.journeys.StepContext
import pouledroid.journeys.TestPlanRunner
import pouledroid.journeys.YamlJourneyStore
import pouledroid.pool.Backend
import pouledroid.pool.Pool

/** Everything the tools work with. */
class AppContext(
    val config: Config,
    val pool: Pool,
    val sessions: SessionManager,
    val store: JourneyStore,
    val installer: ApkInstaller,
    val plans: TestPlanRunner,
    val uploads: ApkUploads = ApkUploads(config.stateDir.resolve("uploads")),
)

/** The composition root: the one place where the concrete classes are chosen and wired together. */
fun createContext(
    config: Config,
    backend: Backend,
    pool: Pool = Pool(config, backend),
    store: JourneyStore = YamlJourneyStore(config.journeysPath),
    stepContext: (pouledroid.domain.Device, ApkInstaller) -> StepContext = { device, installer -> StepContext(device, installer) },
): AppContext {
    val installer = ApkInstaller(config.stateDir)
    val sessions = SessionManager(pool) { device -> stepContext(device, installer).restrictShell(config.allowShell) }
    val plans = TestPlanRunner(sessions, store, installer, config.runsPath)
    return AppContext(config, pool, sessions, store, installer, plans)
}

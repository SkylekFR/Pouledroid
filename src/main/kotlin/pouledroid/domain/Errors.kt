package pouledroid.domain

/**
 * One family of exceptions for every failure we expect (a missing element, a busy pool, a typo
 * in a journey...). Entry points (MCP tools, CLI) show their message to the user or the agent.
 * Any other exception is a bug and is allowed to crash loudly.
 */
open class PouledroidException(message: String) : Exception(message)

/** A command on a device failed: adb error, timeout, crashed emulator... */
class DeviceException(message: String) : PouledroidException(message)

open class PoolException(message: String) : PouledroidException(message)

/** Every emulator is leased and none freed up in time. */
class PoolBusyException(message: String) : PoolException(message)

/** Unknown, expired or broken lease. */
class LeaseException(message: String) : PoolException(message)

/** Invalid journey, step or parameter: the author's mistake, fixable by editing the journey. */
class JourneyException(message: String) : PouledroidException(message)

/** A valid step did not succeed on the device (element missing, app did not start...). */
class StepFailedException(message: String) : PouledroidException(message)

/** The local installation could not be completed. */
class SetupException(message: String) : PouledroidException(message)

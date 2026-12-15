"""One exception hierarchy, so entry points (MCP tools, CLI) can report every expected
failure the same way, with a readable message, and let real bugs crash loudly."""


class PouledroidError(Exception):
    """Base of every anticipated failure. The message is meant for the user / agent."""


class DeviceError(PouledroidError):
    """A command on a device failed (adb error, timeout, crashed emulator...)."""


class PoolError(PouledroidError):
    pass


class PoolBusy(PoolError):
    """Every emulator is leased and none freed up in time."""


class LeaseError(PoolError):
    """Unknown, expired or broken lease."""


class JourneyError(PouledroidError, ValueError):
    """Invalid journey, step or parameter (the author's mistake, fixable by editing)."""


class StepFailed(PouledroidError):
    """A valid step did not succeed on the device (element missing, app did not start...)."""


class SetupError(PouledroidError):
    """Local installation could not be completed."""

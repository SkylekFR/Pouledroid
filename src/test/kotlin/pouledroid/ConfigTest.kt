package pouledroid

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ConfigTest {
    @Test
    fun `boolean config accepts native values and supported strings`() {
        assertEquals(false, Config.fromValues(mapOf("headless" to false)).headless)
        assertEquals(true, Config.fromValues(mapOf("headless" to "YES")).headless)
        assertEquals(false, Config.fromValues(mapOf("headless" to "0")).headless)
        assertEquals(false, Config.fromValues(mapOf("reset_on_release" to "false")).resetOnRelease)
    }

    @Test
    fun `invalid boolean config values are rejected`() {
        val error = assertFailsWith<IllegalArgumentException> {
            Config.fromValues(mapOf("allow_shell" to "sometimes"))
        }

        assertEquals("config allow_shell must be a boolean, got 'sometimes'", error.message)
        val resetError = assertFailsWith<IllegalArgumentException> {
            Config.fromValues(mapOf("reset_on_release" to "ture"))
        }
        assertEquals("config reset_on_release must be a boolean, got 'ture'", resetError.message)
    }
}

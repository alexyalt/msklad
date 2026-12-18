package ru.msklad.scanner.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.testing.MapPrefs

/**
 * Хранилище настроек поверх [Prefs] (1.13.0): значения по умолчанию, чтение прежних ключей
 * `SharedPreferences` «settings» и границы размера пачки. Проверяется на [MapPrefs].
 */
class SettingsStoreTest {

    private val prefs = MapPrefs()
    private val store = SettingsStore(prefs)

    @Test
    fun `пустое хранилище даёт значения по умолчанию`() {
        val s = store.load()

        assertEquals(Settings(), s)
    }

    @Test
    fun `старые ключи настроек читаются как раньше`() {
        prefs.putString("login", "user")
        prefs.putString("password", "secret")
        prefs.putString("move", "П-1")
        prefs.putString("print_server", "192.168.1.10:8080")
        prefs.putString("supply", "О-2")
        prefs.putString("loss", "С-3")
        prefs.putBoolean("internal_barcodes_only", true)
        prefs.putInt("batch_size", 120)
        prefs.putBoolean("stock_search_enabled", true)

        val s = store.load()

        assertEquals("user", s.login)
        assertEquals("secret", s.password)
        assertEquals("П-1", s.moveInput)
        assertEquals("192.168.1.10:8080", s.printServer)
        assertEquals("О-2", s.supplyInput)
        assertEquals("С-3", s.lossInput)
        assertTrue(s.internalBarcodesOnly)
        assertEquals(120, s.batchSize)
        assertTrue(s.stockSearchEnabled)
        assertTrue(s.hasCredentials)
    }

    @Test
    fun `размер пачки ниже минимума поднимается до минимума`() {
        prefs.putInt("batch_size", 0)

        assertEquals(Settings.MIN_BATCH, store.load().batchSize)
    }

    @Test
    fun `размер пачки выше максимума опускается до максимума`() {
        prefs.putInt("batch_size", 9999)

        assertEquals(Settings.MAX_BATCH, store.load().batchSize)
    }

    @Test
    fun `сохранение пишет все ключи и читается обратно`() {
        val original = Settings(
            login = "user",
            password = "secret",
            moveInput = "П-1",
            printServer = "10.0.0.5:8080",
            supplyInput = "О-2",
            lossInput = "С-3",
            internalBarcodesOnly = true,
            batchSize = 77,
            stockSearchEnabled = true,
        )

        store.save(original)

        assertEquals(original, store.load())
        assertEquals("user", prefs.getString("login"))
        assertEquals("secret", prefs.getString("password"))
        assertEquals("П-1", prefs.getString("move"))
        assertEquals("10.0.0.5:8080", prefs.getString("print_server"))
        assertEquals("О-2", prefs.getString("supply"))
        assertEquals("С-3", prefs.getString("loss"))
        assertTrue(prefs.getBoolean("internal_barcodes_only", false))
        assertEquals(77, prefs.getInt("batch_size", 0))
        assertTrue(prefs.getBoolean("stock_search_enabled", false))
    }

    @Test
    fun `сохранение ограничивает размер пачки границами`() {
        store.save(Settings(batchSize = 0))
        assertEquals(Settings.MIN_BATCH, prefs.getInt("batch_size", 0))

        store.save(Settings(batchSize = 100_000))
        assertEquals(Settings.MAX_BATCH, prefs.getInt("batch_size", 0))
    }

    @Test
    fun `сохранение не трогает чужие ключи`() {
        prefs.putString("other", "keep")
        store.save(Settings(login = "user"))

        assertEquals("keep", prefs.getString("other"))
    }

    @Test
    fun `без логина или пароля учётных данных нет`() {
        store.save(Settings(login = "user", password = ""))
        assertFalse(store.load().hasCredentials)

        store.save(Settings(login = "user", password = "secret"))
        assertTrue(store.load().hasCredentials)
    }
}

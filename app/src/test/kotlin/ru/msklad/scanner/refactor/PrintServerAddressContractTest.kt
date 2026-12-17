package ru.msklad.scanner.refactor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.msklad.scanner.data.PrintServerAddress

/**
 * Контракт разбора адреса сервера печати этикеток (data/LabelClient.kt).
 *
 * Пользователь вводит адрес руками в настройках, поэтому все варианты ввода
 * закрепляются до того, как `LabelClient`/`LabelViewModel` будут трогать.
 */
class PrintServerAddressContractTest {

    @Test
    fun `голый адрес получает http и порт по умолчанию`() {
        assertEquals("http://192.168.1.5:5000", PrintServerAddress.parse("192.168.1.5"))
        assertEquals("http://label-server.tail.ts.net:5000", PrintServerAddress.parse("label-server.tail.ts.net"))
    }

    @Test
    fun `порт из ввода сохраняется`() {
        assertEquals("http://192.168.1.5:8080", PrintServerAddress.parse("192.168.1.5:8080"))
        assertEquals("http://192.168.1.5:8080", PrintServerAddress.parse("http://192.168.1.5:8080"))
    }

    @Test
    fun `схема https и завершающий слеш принимаются, наружу всегда http`() {
        assertEquals("http://label.local:5000", PrintServerAddress.parse("https://label.local/"))
        assertEquals("http://label.local:5000", PrintServerAddress.parse("  label.local  "))
    }

    @Test
    fun `недопустимые адреса отклоняются`() {
        assertNull(PrintServerAddress.parse(""))
        assertNull(PrintServerAddress.parse("   "))
        assertNull(PrintServerAddress.parse("http://"))
        assertNull(PrintServerAddress.parse("плохой адрес"))
        assertNull(PrintServerAddress.parse("label.local:0"))
        assertNull(PrintServerAddress.parse("label.local:70000"))
    }
}

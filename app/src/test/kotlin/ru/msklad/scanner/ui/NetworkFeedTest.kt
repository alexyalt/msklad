package ru.msklad.scanner.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Живая лента сетевых запросов для блока результата (вынесена из MainViewModel, 1.13.0). */
class NetworkFeedTest {

    @Test
    fun `до старта задачи показывать нечего`() {
        assertNull(NetworkFeed().progress())
    }

    @Test
    fun `после старта виден заголовок и пустой хвост`() {
        val feed = NetworkFeed()
        feed.start("Загрузка базы")

        assertEquals("Загрузка базы" to "", feed.progress())
    }

    @Test
    fun `показываются последние пять строк`() {
        val feed = NetworkFeed()
        feed.start("Отправка")
        for (i in 1..7) feed.add("строка $i")

        assertEquals("Отправка" to "строка 3\nстрока 4\nстрока 5\nстрока 6\nстрока 7", feed.progress())
    }

    @Test
    fun `длинная строка обрезается до 80 символов с многоточием`() {
        val feed = NetworkFeed()
        feed.start("Загрузка")
        feed.add("x".repeat(200))

        val tail = feed.progress()!!.second
        assertEquals(80, tail.length)
        assertEquals("x".repeat(79) + "\u2026", tail)
    }

    @Test
    fun `строка ровно в 80 символов не обрезается`() {
        val feed = NetworkFeed()
        feed.start("Загрузка")
        feed.add("y".repeat(80))

        assertEquals("y".repeat(80), feed.progress()!!.second)
    }

    @Test
    fun `в буфере остаются последние строки, старые вытесняются`() {
        val feed = NetworkFeed(maxLine = 10, maxLines = 3, visible = 3)
        feed.start("Задача")
        for (i in 1..5) feed.add("$i")

        assertEquals("3\n4\n5", feed.progress()!!.second)
    }

    @Test
    fun `повторный старт очищает ленту`() {
        val feed = NetworkFeed()
        feed.start("Первая")
        feed.add("старая строка")
        feed.start("Вторая")

        assertEquals("Вторая" to "", feed.progress())
    }

    @Test
    fun `после остановки задачи лента не показывается`() {
        val feed = NetworkFeed()
        feed.start("Загрузка")
        feed.add("строка")
        feed.stop()

        assertNull(feed.progress())
        assertNull(feed.task)
    }
}

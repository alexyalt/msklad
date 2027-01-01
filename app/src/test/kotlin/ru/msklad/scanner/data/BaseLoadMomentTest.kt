package ru.msklad.scanner.data

import com.google.gson.JsonObject
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import ru.msklad.scanner.testing.FakeMoySkladApi
import ru.msklad.scanner.testing.TestStrings

/**
 * Остатки базы перемещения берутся на дату (момент) загруженного перемещения, а не на текущий
 * момент: в отчёт `report/stock/all` уходит фильтр `store=<склад>;moment=<ГГГГ-ММ-ДД ЧЧ:мм:сс>`
 * (МСК) отдельно для склада-источника и склада-получателя.
 */
class BaseLoadMomentTest {

    private val api = FakeMoySkladApi()
    private val repository = DocumentRepository(api)

    private val storeA = "https://api.moysklad.ru/api/remap/1.2/entity/store/10"
    private val storeB = "https://api.moysklad.ru/api/remap/1.2/entity/store/20"

    private fun move(moment: String?) = DocInfo(
        type = DocumentType.MOVE,
        id = "doc-1",
        name = "Перемещение 1",
        store = StoreRef(storeA, "Склад А"),
        target = StoreRef(storeB, "Склад Б"),
        moment = moment,
    )

    private fun productHref(n: Int) =
        "https://api.moysklad.ru/api/remap/1.2/entity/product/00000000-0000-0000-0000-0000000000%02d".format(n)

    private fun stockRow(n: Int, qty: Double): JsonObject = JsonObject().apply {
        addProperty("name", "Товар $n")
        addProperty("code", "00$n")
        addProperty("stock", qty)
        add(
            "meta",
            JsonObject().apply {
                addProperty("href", productHref(n))
                addProperty("type", "product")
            },
        )
    }

    /** Карточка товара для добора штрихкодов (после остатков `loadBase` читает карточки). */
    private fun withCard(n: Int): FakeMoySkladApi = api.withCard(
        "product",
        JsonObject().apply {
            addProperty("id", "00000000-0000-0000-0000-0000000000%02d".format(n))
            add("meta", JsonObject().apply { addProperty("href", productHref(n)) })
        },
    )

    @Before
    fun setUp() {
        TestStrings.install()
    }

    @Test
    fun `остатки обоих складов запрашиваются на момент перемещения`() = runTest {
        api.withStockRow(storeA, stockRow(1, 5.0))
        api.withStockRow(storeB, stockRow(1, 2.0))
        withCard(1)

        val base = repository.loadBase(move("2026-12-17T16:45:00.000+03:00"))

        assertEquals(
            listOf(
                "store=$storeA;moment=2026-12-17 16:45:00",
                "store=$storeB;moment=2026-12-17 16:45:00",
            ),
            api.stockFilters,
        )
        assertEquals("17.12.2026 16:45", base.moment)
        assertEquals(1, base.items.size)
    }

    @Test
    fun `без момента перемещения остатки берутся на текущий момент`() = runTest {
        api.withStockRow(storeA, stockRow(1, 5.0))
        withCard(1)

        val base = repository.loadBase(move(null))

        assertEquals(listOf("store=$storeA", "store=$storeB"), api.stockFilters)
        assertNull(base.moment)
    }

    @Test
    fun `момент в другом поясе пересчитывается в московское время`() = runTest {
        api.withStockRow(storeA, stockRow(1, 5.0))
        withCard(1)

        val base = repository.loadBase(move("2026-12-17T16:45:00+05:00"))

        assertTrue(api.stockFilters.first().endsWith(";moment=2026-12-17 14:45:00"))
        assertEquals("17.12.2026 16:45", base.moment)
    }
}

package ru.msklad.scanner.ui

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.msklad.scanner.data.DocInfo
import ru.msklad.scanner.data.DocumentType
import ru.msklad.scanner.data.OfflineSnapshot
import ru.msklad.scanner.data.OfflineStore
import ru.msklad.scanner.data.SettingsStore
import ru.msklad.scanner.data.StockDirectory
import ru.msklad.scanner.data.StockStore
import ru.msklad.scanner.data.StoreRef
import ru.msklad.scanner.data.WorkMode
import ru.msklad.scanner.testing.MapPrefs

/**
 * Выбор режима работы на экране настроек (1.17.0): «Инвентаризация» / «Перемещения».
 *
 * Сохраняется сразу при переключении, как и переключатель универсального поиска: уход с экрана
 * настроек без «Начать» не должен терять выбор. Проверяется без Android — на [MapPrefs].
 */
class ScreenSettingsModeTest {

    private val prefs = MapPrefs()
    private val settingsStore = SettingsStore(prefs)
    private val store = OfflineStore(prefs, MapPrefs())
    private val stockStore = StockStore(MapPrefs())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val host = RecordingHost()

    private fun screenSettings(mode: WorkMode = WorkMode.INVENTORY): ScreenSettings {
        settingsStore.save(settingsStore.load().copy(workMode = mode))
        return ScreenSettings(settingsStore, store, stockStore, scope, host)
    }

    @Test
    fun `по умолчанию режим инвентаризации`() {
        val screen = ScreenSettings(settingsStore, store, stockStore, scope, host)

        assertEquals(WorkMode.INVENTORY, screen.current.workMode)
        assertTrue(host.modes.isEmpty())
    }

    @Test
    fun `выбор перемещений сохраняется сразу и уходит на главный экран`() {
        val screen = screenSettings()

        screen.setWorkMode(WorkMode.RELOCATION)

        assertEquals(WorkMode.RELOCATION, screen.current.workMode)
        assertEquals(WorkMode.RELOCATION, settingsStore.load().workMode)
        assertEquals("relocation", prefs.getString("work_mode"))
        assertEquals(listOf(WorkMode.RELOCATION), host.modes)
    }

    @Test
    fun `возврат к инвентаризации тоже сохраняется сразу`() {
        val screen = screenSettings(WorkMode.RELOCATION)

        screen.setWorkMode(WorkMode.INVENTORY)

        assertEquals(WorkMode.INVENTORY, settingsStore.load().workMode)
        assertEquals(listOf(WorkMode.INVENTORY), host.modes)
    }

    @Test
    fun `повторный выбор того же режима не пересохраняет и не шлёт событие`() {
        val screen = screenSettings(WorkMode.RELOCATION)

        screen.setWorkMode(WorkMode.RELOCATION)

        assertEquals(WorkMode.RELOCATION, screen.current.workMode)
        assertTrue(host.modes.isEmpty())
    }

    @Test
    fun `reload читает режим из настроек — правка на другом экране не теряется`() {
        val screen = screenSettings(WorkMode.INVENTORY)

        settingsStore.save(settingsStore.load().copy(workMode = WorkMode.RELOCATION))
        screen.reload()

        assertEquals(WorkMode.RELOCATION, screen.current.workMode)
        assertTrue(WorkMode.RELOCATION in host.modes)
    }

    @Test
    fun `режим не сбрасывает загруженный документ и справочник`() {
        val screen = screenSettings()
        host.docs[DocumentType.MOVE] = DocInfo(
            type = DocumentType.MOVE,
            id = "m-1",
            name = "Перемещение №1",
            store = StoreRef("https://api.moysklad.ru/api/remap/1.2/entity/store/s1", "Склад А"),
            moment = "2027-01-01T10:00:00.000+03:00",
        )

        screen.setWorkMode(WorkMode.RELOCATION)

        assertEquals("Перемещение №1", host.docs[DocumentType.MOVE]?.name)
        assertEquals(setOf(DocumentType.MOVE), screen.selectableTypes())
    }

    private class RecordingHost : SettingsHost {
        val docs = mutableMapOf<DocumentType, DocInfo>()
        var snapshot = OfflineSnapshot()
        var directory = StockDirectory()
        val modes = mutableListOf<WorkMode>()

        override val currentDocs: Map<DocumentType, DocInfo> get() = docs
        override val currentSnapshot: OfflineSnapshot get() = snapshot
        override val currentStockDirectory: StockDirectory get() = directory

        override fun setStockSearchEnabledValue(enabled: Boolean) = Unit
        override fun setWorkModeValue(mode: WorkMode) { modes += mode }
        override fun setDocsValue(docs: Map<DocumentType, DocInfo>) {
            this.docs.clear()
            this.docs.putAll(docs)
        }
        override fun setSnapshotValue(snapshot: OfflineSnapshot) { this.snapshot = snapshot }
        override fun setDocTypeValue(type: DocumentType) = Unit
        override fun setScannerOnValue(on: Boolean) = Unit
        override fun setStockDirectoryValue(directory: StockDirectory) { this.directory = directory }
    }
}

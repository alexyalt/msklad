# Рефакторинг 1.13.0 — план подготовки

Статус: **завершён** (1.13.0, тег `v1.13.0`). Ветка `refactor/1.13.0-structure` (PR #11 → `main`), CI зелёный после каждого шага.

- Этап 0 — сделан: план и 39 контрактных тестов (`app/src/test/kotlin/ru/msklad/scanner/refactor/`).
- Этап 1 — сделан: `DocumentRepository` 698 → 62 строки (фасад), код разложен на `DocumentLocator`,
  `BaseLoader`, `StockDirectoryLoader`, `PositionWriter`, `UomResolver`, `MoySkladJson`,
  `MoySkladConstants`, `RepositoryReports` (коммит `6526ba8`).
- Этап 2 — сделан: `JournalEditor` + `ScanDedup`, `NetworkFeed`, `ResultRenderer` + `UiText`,
  `SyncFlow` + `SyncHost` (2a, `MainViewModel` 830 → 622, 37 новых JVM-тестов), затем `JournalActions`
  + `JournalHost`, `ScreenSettings` + `SettingsHost`, `NetworkRunner` + `NetworkHost`,
  `OperationRecorder`, `AndroidUiText` (2b, `MainViewModel` 622 → 299 строк).
- Этап 3 — сделан: `RepositoryFactory` (data/) — одна точка сборки `DocumentRepository` из `Settings`,
  используется `MainViewModel`, `SettingsViewModel`, `LabelViewModel`; `SettingsStore` переведён на `Prefs`
  (+`getInt`/`putInt` в `Prefs`, `AndroidPrefs`, `MapPrefs`), Android-обвязка — `settingsStore(context)`;
  добавлен `SettingsStoreTest` (8 тестов на `MapPrefs`).
- Этап 4 — сделан: адаптеры → `ui/adapters/` (`JournalAdapter`, `StoreItemAdapter`, `StockSearchAdapter`),
  диалоги → `ui/dialogs/` (`StoreItemsDialog`, `StockSearchDialog`), маппинг кнопок документов — таблица
  `docButtons: Map<Int, DocumentType>`, помощники полей ввода — в `MainViewModel` (`pickCode`, `pickQuantity`,
  `pickStockCode`, `copyCode`, `quantityAfterStep`). Чтобы уложиться в ≤ 350 строк, дополнительно вынесены
  `CameraController` (камера) и `MainScreenRenderer` (отрисовка), `ResultView`/`Highlight`/`Sound` — в `ResultView.kt`.
  `MainActivity` 766 → 320 строк, CI success.
- Этап 5 — сделан: `OfflineCodec` — ручные `@Suppress("UNCHECKED_CAST")` в разборе с диска заменены
  типизированными хелперами `orElse`/`texts`/`objects`/`numberOrNull`/`mapOrNull`; все ветки
  `OfflineCodecTest`/`OfflineStoreTest` без изменений, CI success (коммит `7dbde68`).
- Этап 6 — сделан: в `.github/workflows/android-ci.yml` добавлены шаг `lintDebug` (отчёт,
  `continue-on-error`) и выгрузка отчёта артефактом `msklad-lint-report`; CI success (коммит `8a9f369`).
- Подписи (вне плана, по просьбе владельца) — сделано: все тексты, которые видит пользователь, — в одном файле
  `app/src/main/res/values/strings.xml` (разметка — `@string/…`, `ui` — `R.string…`, `data`/`api` — `AppText.get`,
  контекст ставит `MskladApp`; в JVM-тестах — `testing/TestStrings`). Технические буквы `П/О/С`
  (`journalLetter` — формат `operations.log`) и строки logcat в файл подписей не входят. CI success (коммит `7de3d81`).

## 1. Зачем и насколько это нужно

Проект здоровый: один модуль `app`, слои `api` → `data` → `ui` разведены по пакетам,
186 юнит-тестов на JVM без Android, CI собирает APK и гоняет тесты на каждый PR и push в `main`.
Переписывать архитектуру и тащить DI-фреймворки не нужно и вредно.

Но три файла уже переросли свои границы и мешают менять код безопасно:

| Файл | Строк | Что внутри |
|---|---:|---|
| `ui/MainViewModel.kt` | 830 | сеть + черновик журнала + синхронизация + тексты результата + звук + сетевой лог |
| `ui/MainActivity.kt` | 766 | экран + три `RecyclerView.Adapter` + два диалога + маппинг кнопок документов |
| `data/DocumentRepository.kt` | 698 | поиск документа + база + справочник складов + запись позиций + разбор JSON + повторы |
| `data/OfflineCodec.kt` | 273 | ручной разбор JSON со `@Suppress("UNCHECKED_CAST")` в двух местах |
| `ui/SettingsActivity.kt` | 359 | экран настроек целиком |

Плюс: `MainViewModel`, `SettingsViewModel`, `LabelViewModel` каждый сами создают
`SettingsStore(app)` и `DocumentRepository(ApiFactory.create(...))` — три точки сборки зависимостей
вместо одной. И ни один из этих файлов не покрыт тестами напрямую: они требуют `Application`/`Context`,
поэтому тесты обходят их стороной.

Вывод: рефакторинг **нужен, но точечный** — разложить три больших файла на части с теми же
поведением и публичными контрактами. Это подготовка к будущим версиям, а не самоцель.

## 2. Принципы

1. **Поведение не меняется.** Ни одного нового пользовательского сценария, ни одного
   изменённого текста сообщения или формата данных. Рефакторинг — только перенос кода.
2. **Сначала сетка, потом перенос.** Каждый этап начинается с проверки, что тесты зелёные
   на текущем `main`, и заканчивается зелёным CI.
3. **Один этап — один PR** (обычный merge-коммит, как в 1.12.0). Ветка живёт до влития,
   после влития удаляется с подтверждением пользователя (правило из `AGENTS.md`).
4. **Фасад вместо слома.** Старые классы (`DocumentRepository`, `MainViewModel`) остаются
   с тем же публичным API и делегируют в новые; вызывающий код и тесты не переписываются.
5. **Без новых зависимостей.** Ни Hilt/Koin, ни Compose, ни Room, ни многомодульность.
   Только Kotlin/Android SDK и то, что уже подключено в `app/build.gradle.kts`.
6. **Версия не поднимается** до отдельного релизного PR (`versionName`/`versionCode` трогаются
   только там, как 1.12.0 / 24 сейчас).

## 3. Что нельзя сломать (инварианты)

- Формат локальной базы: `OfflineSnapshot` schema 3 в `SharedPreferences` `offline_v3`,
  перенос из `offline` (1.7.0) — `OfflineStore` + `OfflineCodec`.
- Справочник складов: `StockDirectory.SCHEMA = 2`, в выдачу и в базу попадают только склады
  нижнего уровня иерархии (`parentHref()`, `StockDirectory`).
- Порядок отправки: оприходование → списание → перемещение (`SyncEngine.push`).
  Существующая строка — `PUT entity/{type}/{id}/positions/{positionId}` с абсолютным количеством,
  новая — `POST`; `PATCH` не используется (405/1039).
- Состояния строки `QUEUED/SENT/CONFIRMED/ERROR`, «запекание» подтверждённых строк в базу (`baked`).
- Формат файла журнала операций (`operations.log`, `;`-разделитель, 7 полей, глубина 3 суток)
  и текст его выгрузки.
- Формат текстовой выгрузки журнала `X;код;кол-во;;` (`OfflineExport`).
- Ключи `SharedPreferences` настроек: `login`, `password`, `move`, `print_server`, `supply`, `loss`,
  `internal_barcodes_only`, `batch_size`, `stock_search_enabled`.
- Тексты сообщений пользователю (строковые ресурсы и литералы `ApiException`) — дословно.
- Новые контрактные тесты в `app/src/test/kotlin/ru/msklad/scanner/refactor/` — должны остаться
  зелёными на протяжении всего рефакторинга и не меняться.

## 4. Этапы

### Этап 0 — страховочная сетка (сделано в этой ветке)

Добавлены контрактные тесты на непокрытые чистые модули (7 файлов, см.
`app/src/test/kotlin/ru/msklad/scanner/refactor/README.md`):

- `FormatContractTest` — `formatQuantity` / `withUom`;
- `JsonContractTest` — `obj`, `str`, `number`, `rows`, `href`, `parentHref`, `metaType`;
- `OfflineExportContractTest` — формат выгрузки;
- `SettingsContractTest` — значения по умолчанию, `hasCredentials`, `documentNumber`, границы пачки;
- `PrintServerAddressContractTest` — разбор адреса сервера печати;
- `DocumentTypeContractTest` — `apiName` (`move`/`enter`/`loss`), `hasTarget`, буквы `П`/`О`/`С`;
- `NormalizeCodeContractTest` — нормализация кода.

Критерий: CI на ветке — `testDebugUnitTest` + `assembleDebug` success, старые 186 тестов не изменены.

### Этап 1 — развязать `DocumentRepository` (698 строк)

Выделить из него четыре класса с внутренней видимостью и оставить `DocumentRepository` фасадом
с текущим публичным API:

| Новый класс | Что забирает | Откуда |
|---|---|---|
| `DocumentLocator` | `findDocument`, `document`, `toDocInfo`, `firstRef`, `storeRef`, `storeName`, `requestDocument`, `requestList` | `DocumentRepository.kt` |
| `BaseLoader` | `loadBase`, `fillBarcodes`, `cardBarcodes`, `stockRows`, `barcodes`, `stockQuantity`, `uomName`, `uomDictionary`, `uuidOf`, `withRetry` | `DocumentRepository.kt` |
| `StockDirectoryLoader` | `loadStockDirectory`, обход страниц `stores`/`assortmentPage`, отбор нижнего уровня | `DocumentRepository.kt` + `StockDirectory.kt` |
| `PositionWriter` | `positions`, `quantities`, `putPositions`, `deliveredQuantities`, `amountFor`, `assortmentLink`, `quantityBody`, `newPositionBody`, `reasonOf`, `errorMessageOf` | `DocumentRepository.kt` |

`withRateLimitRetry`, `apiCall`, `ApiException` не трогать.
Критерий: `DocumentRepository.kt` ≤ 120 строк (только конструктор + делегирование), каждый
новый файл ≤ 280 строк; `DocumentRepositoryTest`, `BarcodeBaseLoadTest`, `StockDirectoryTest`,
`SyncEngineTest`, `WorkflowScenarioTest` проходят без единой правки.

### Этап 2 — `MainViewModel` (830 строк) → тонкий держатель состояния

Вынести из него то, что не требует Android-контекста:

| Новый класс | Что забирает |
|---|---|
| `JournalEditor` (чистый, `data/`) | добавление строки, дедупликация `DEDUP_MS`, `adjust`, `remove`, `clearJournal`, `fillLoss`, `markSent`, начисление `baseline` |
| `ResultRenderer` / `UiText` (интерфейс) | `refreshResult`, `summaryLines`, `documentTitle`, `apply(outcome)` — строки передаются через интерфейс, а не через `getString` внутри логики |
| `NetworkFeed` | кольцевой буфер `networkLines`, `onNetworkLine`, `renderNetworkProgress` |
| `SyncFlow` (use-case без `Application`) | `loadBase`, `loadStockDirectory`, `sync`, `checkDelivery`, `resolveDoc` — через фабрику репозитория и `UiText` |

`MainViewModel` остаётся `AndroidViewModel` и держит `StateFlow`/`Channel`, но его тело —
вызовы новых классов. Критерий: `MainViewModel.kt` ≤ 300 строк; для `JournalEditor`,
`ResultRenderer`, `NetworkFeed` добавлены JVM-тесты (дубль в пределах `DEDUP_MS`, правка количества
ниже нуля, удаление, очистка, расчёт `summaryLines`).

### Этап 3 — одна точка сборки зависимостей

- `RepositoryFactory` (или `AppGraph`) — одно место, где из `Settings` создаётся `DocumentRepository`
  (`ApiFactory.create(login, password, onLine)`); `MainViewModel`, `SettingsViewModel`, `LabelViewModel`
  берут его оттуда.
- `SettingsStore` перевести на `Prefs` (по образцу `OfflineStore`): конструктор `SettingsStore(prefs)`,
  `androidPrefs(context, "settings")` как обвязка. Ключи не менять.
- Критерий: в `ui/*` не осталось прямых вызовов `ApiFactory.create` и `new SettingsStore(...)`;
  добавлены `SettingsStoreTest` на `MapPrefs` (значения по умолчанию, загрузка старых ключей,
  `coerceIn` для `batch_size`).

### Этап 4 — `MainActivity` (766 строк)

- Вынести `JournalAdapter`, `StoreItemAdapter`, `StockSearchAdapter` в `ui/adapters/`
  (по файлу на адаптер), диалоги выбора склада и поиска — в `ui/dialogs/`.
- Маппинг кнопок документов (`docButtonId` / `docFromButtonId`) заменить таблицей `Map<Int, DocumentType>`.
- `stepQuantity`, `pickCode`, `pickStockCode`, `copyCodeToInput` перенести в `MainViewModel`.
- Критерий: `MainActivity.kt` ≤ 350 строк; поведение на устройстве не меняется (см. чек-лист §6).

### Этап 5 — `OfflineCodec` (273 строки)

Убрать ручные `@Suppress("UNCHECKED_CAST")` в разборе JSON, переписав два места на типизированные
хелперы; все ветки `OfflineCodecTest` (367 строк) остаются без изменений.
Критерий: `@Suppress("UNCHECKED_CAST")` в файле нет, `OfflineCodecTest` и `OfflineStoreTest` зелёные.

### Этап 6 — статические проверки в CI

Добавить в `.github/workflows/android-ci.yml` шаг `./gradlew lintDebug` (отчёт, без падения сборки
на первом этапе) и, по желанию, `detekt`. Форматирование не навязывать — стиль проекта оставить.

### Этап 7 — документация и релиз

- `ARCHITECTURE.md`: обновить карту модулей под новые файлы.
- `WORKBOOK.md`: запись по каждому этапу (коммит, CI, что перенесено).
- Релиз — отдельным PR уже после всех этапов: версия `1.13.0`, тег `v1.13.0`, APK из артефакта
  зелёной сборки merge-коммита `main`, как делали 1.12.0.

## 5. Порядок работы и проверки

1. Перед этапом: `git fetch origin && git checkout main && git reset --hard origin/main`,
   убедиться, что CI на последнем `main` зелёный.
2. Ветка этапа от `main`: `refactor/1.13.0-<этап>`, работа — отдельными осмысленными коммитами
   на русском (правило `AGENTS.md`), push после каждого коммита.
3. После каждого этапа: PR в `main`, дождаться `testDebugUnitTest` + `assembleDebug` success,
   влиять merge-коммитом (не squash), ветку удалять после подтверждения.
4. Если по ходу выяснилось, что поведение всё же приходится менять — остановиться, вынести
   это в отдельную задачу и записать в `WORKBOOK.md`, не смешивать с переносом.

## 6. Ручной чек-лист на устройстве (после этапов 2–4)

1. Установить APK поверх 1.12.0 — журнал, база и настройки на месте.
2. Скан штрихкода и ручной ввод кода — позиция добавляется, остатки «ИЗ → В» верные.
3. Повторное сканирование того же кода в пределах секунды — дубль не добавляется.
4. Правка количества «+/−» и удаление строки, «Очистить» спрашивает «Очистить журнал?».
5. «Заполнить списание» — строки появляются, остатки не уходят в минус.
6. Переключатель поиска по складам в настройках: включили — база скачалась, выключили — удалилась.
7. Лупы: поиск во всплывающем окне находит по коду, штрихкоду, артикулу и названию; нажатие
   копирует код в поле ввода.
8. Синхронизация: строки уходят в документ, повторная синхронизация не удваивает количество.
9. Печать этикетки по адресу сервера из настроек.

## 7. Критерии готовности всего рефакторинга

- [x] Все этапы 0–7 влиты в `main`, CI зелёный на каждом merge-коммите.
- [x] `MainViewModel` ≤ 300, `MainActivity` ≤ 350, `DocumentRepository` ≤ 120 строк;
      новые файлы — не больше 280 строк.
- [x] 186 старых тестов + контрактные тесты из `refactor/` + новые JVM-тесты этапов 2–3 зелёные,
      старые тесты не изменялись (кроме добавленных).
- [x] Старые сохранения (schema 3 и перенос из 1.7.0) читаются на 1.13.0 (покрыто `OfflineCodecTest`/`OfflineStoreTest`).
- [ ] Ручной чек-лист §6 пройден на реальном складе (за владельцем).
- [x] `ARCHITECTURE.md` и `WORKBOOK.md` обновлены.

## 8. Чего сознательно не делаем

- Не переписываем UI и не вводим Compose; не трогаем `labelserver`.
- Не меняем сетевой слой (Retrofit/OkHttp/Gson) и не переходим на другой HTTP-клиент.
- Не вводим DI-фреймворк и не делим проект на модули — для одного модуля на 3.5 тыс. строк
  это лишняя сложность.
- Не «улучшаем» попутно логику синхронизации, округлений и поиска: любые изменения поведения —
  отдельная задача после рефакторинга.
- Не поднимаем версию и не публикуем релиз до окончания этапов.

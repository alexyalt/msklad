# Страховочные тесты рефакторинга

Тесты в этой папке (`ru.msklad.scanner.refactor`)— контракты, которые рефакторинг
1.13.0 не имеет права нарушить. Они не проверяют новое поведение: все они зелёные
на 1.12.0 и описывают то, как код ведёт себя сейчас.

| Файл | Что закрепляет |
|---|---|
| `FormatContractTest.kt` | `formatQuantity` / `withUom`: округление и вид чисел в журнале и выгрузке |
| `JsonContractTest.kt` | хелперы `api/Json.kt`: `obj`, `str`, `number`, `rows`, `href`, `parentHref`, `metaType` |
| `OfflineExportContractTest.kt` | формат текстовой выгрузки `X;код;кол-во;;` |
| `SettingsContractTest.kt` | значения по умолчанию, `hasCredentials`, `documentNumber`, границы пачки |
| `PrintServerAddressContractTest.kt` | разбор адреса сервера печати в настройках |
| `DocumentTypeContractTest.kt` | `apiName` (`move`/`enter`/`loss`), `hasTarget`, буквы `П`/`О`/`С` |
| `NormalizeCodeContractTest.kt` | нормализация кода товара перед поиском |

План этапов и критерии готовности — в `docs/REFACTORING.md` в корне репозитория.

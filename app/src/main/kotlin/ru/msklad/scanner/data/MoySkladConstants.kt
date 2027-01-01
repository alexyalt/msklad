package ru.msklad.scanner.data

/**
 * Константы запросов к МойСкладу, общие для классов пакета.
 *
 * Вынесены из `DocumentRepository` при разбиении на части (1.13.0); значения не менялись.
 */

/** UUID документа: по нему вход в настройках отличается от номера. */
internal val UUID_REGEX = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
internal const val PAGE_LIMIT = 1000
internal const val MAX_PAGES = 50
internal const val UOM_LIMIT = 1000
internal const val BARCODE_BATCH = 50
/** Сколько складов за раз спрашивать в отчёте «Остатки по ячейкам» (`filter=storeId=…,….`). */
internal const val SLOT_STORE_BATCH = 20
/** Ответы сервера, при которых необязательные данные (ячейки) просто пропускаются. */
internal val OPTIONAL_HTTP_CODES = setOf(400, 403, 404, 412)
internal const val RATE_LIMIT_RETRIES = 3
internal const val RATE_LIMIT_PAUSE_MS = 1000L
internal const val NETWORK_ATTEMPTS = 3
internal const val NETWORK_RETRY_DELAY_MS = 700L
internal const val EPSILON = 1e-9
/** Поля штрихкода в API 1.2: объект `barcodes[]` хранит значение в поле своего формата. */
internal val BARCODE_FIELDS = listOf("ean13", "ean8", "code128", "gtin", "upc", "code", "barcode", "value")

/**
 * Где в ответе документа лежит склад. У перемещения это `sourceStore`, у оприходования
 * и списания — `store`; старые имена оставлены запасным вариантом.
 */
internal val SOURCE_FIELDS = mapOf(
    DocumentType.MOVE to listOf("sourceStore", "store"),
    DocumentType.SUPPLY to listOf("store", "sourceStore"),
    DocumentType.LOSS to listOf("store", "sourceStore"),
)

/** Склад-получатель есть только у перемещения: `targetStore`, в старом виде — `target`. */
internal val TARGET_FIELDS = mapOf(
    DocumentType.MOVE to listOf("targetStore", "target"),
)

/** Поля, по которым ищем товар точным фильтром на экране печати этикеток. */
internal val SEARCH_FIELDS = listOf("code", "article", "barcode")

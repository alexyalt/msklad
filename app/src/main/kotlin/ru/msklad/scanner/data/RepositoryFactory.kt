package ru.msklad.scanner.data

import ru.msklad.scanner.api.ApiFactory

/**
 * Единственное место, где из [Settings] собирается [DocumentRepository] (1.13.0): раньше
 * `ApiFactory.create(...)` звали из MainViewModel, SettingsViewModel и LabelViewModel по-своему.
 * Само создание клиента не менялось; лента запросов главного экрана передаётся снаружи.
 */
object RepositoryFactory {

    fun create(settings: Settings, onNetworkLine: ((String) -> Unit)? = null): DocumentRepository =
        DocumentRepository(ApiFactory.create(settings.login, settings.password, onNetworkLine))
}

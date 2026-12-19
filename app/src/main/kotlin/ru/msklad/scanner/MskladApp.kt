package ru.msklad.scanner

import android.app.Application

/** Приложение: точка инициализации [AppText] — подписи из strings.xml для кода без Context. */
class MskladApp : Application() {
    override fun onCreate() {
        super.onCreate()
        AppText.init(this)
    }
}

package ru.msklad.scanner

import android.content.Context
import androidx.annotation.StringRes

/**
 * Единая точка чтения подписей из `res/values/strings.xml` для кода без Context (data и api).
 *
 * Контекст приложения ставится один раз в [MskladApp.onCreate]. В JVM-тестах Android-ресурсов нет,
 * поэтому вместо них подставляется [useResolver] (см. testing/TestStrings).
 */
object AppText {
    private var context: Context? = null
    private var resolver: ((Int, Array<out Any>) -> String)? = null

    fun init(context: Context) {
        this.context = context.applicationContext
    }

    /** Подмена для JVM-тестов: те же строки читаются из strings.xml без Android. */
    fun useResolver(resolver: ((Int, Array<out Any>) -> String)?) {
        this.resolver = resolver
    }

    fun get(@StringRes id: Int, vararg args: Any): String {
        context?.let { return it.getString(id, *args) }
        return resolver?.invoke(id, args) ?: ""
    }
}

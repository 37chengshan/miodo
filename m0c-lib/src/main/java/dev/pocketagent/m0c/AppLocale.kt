package dev.pocketagent.m0c

import android.content.Context
import android.content.res.Configuration

/** Windows drawn outside an activity speak the app's language: a service's own resources follow the system's. */
object AppLocale {
    fun context(base: Context): Context {
        val locales = runCatching { base.getSystemService(android.app.LocaleManager::class.java)?.applicationLocales }.getOrNull()
        if (locales == null || locales.isEmpty) return base
        return base.createConfigurationContext(Configuration(base.resources.configuration).apply { setLocales(locales) })
    }
}

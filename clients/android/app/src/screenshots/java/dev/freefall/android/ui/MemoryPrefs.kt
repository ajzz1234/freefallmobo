package dev.freefall.android.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences

/** Layoutlib's SharedPreferences is a stub; screenshots keep settings in memory instead. */
class MemoryContext(base: Context) : ContextWrapper(base) {
    private val all = HashMap<String, MemoryPrefs>()
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = all.getOrPut(name) { MemoryPrefs() }
    override fun getApplicationContext(): Context = this
}

class MemoryPrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    override fun getAll(): Map<String, *> = m
    override fun getString(k: String, d: String?) = m[k] as String? ?: d
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(k: String, d: Set<String>?) = m[k] as Set<String>? ?: d
    override fun getInt(k: String, d: Int) = m[k] as Int? ?: d
    override fun getLong(k: String, d: Long) = m[k] as Long? ?: d
    override fun getFloat(k: String, d: Float) = m[k] as Float? ?: d
    override fun getBoolean(k: String, d: Boolean) = m[k] as Boolean? ?: d
    override fun contains(k: String) = k in m
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private fun set(k: String, v: Any?) = apply { if (v == null) m.remove(k) else m[k] = v }
        override fun putString(k: String, v: String?) = set(k, v)
        override fun putStringSet(k: String, v: Set<String>?) = set(k, v)
        override fun putInt(k: String, v: Int) = set(k, v)
        override fun putLong(k: String, v: Long) = set(k, v)
        override fun putFloat(k: String, v: Float) = set(k, v)
        override fun putBoolean(k: String, v: Boolean) = set(k, v)
        override fun remove(k: String) = set(k, null)
        override fun clear() = apply { m.clear() }
        override fun commit() = true
        override fun apply() {}
    }
}

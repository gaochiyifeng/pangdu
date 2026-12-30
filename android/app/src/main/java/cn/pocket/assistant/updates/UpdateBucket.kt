package cn.pocket.assistant.updates

import android.content.Context

/** One non-unique random group per installation, shared by daily and manual checks. */
internal object UpdateBucket {
    private const val KEY = "rollout_bucket_v1"

    fun reader(app: Context): () -> Int? = {
        try {
            val prefs = app.getSharedPreferences("software_updates", Context.MODE_PRIVATE)
            resolve({ prefs.getInt(KEY, -1) }, { prefs.edit().putInt(KEY, it).commit() })
        } catch (_: RuntimeException) {
            null
        }
    }

    @Synchronized
    internal fun resolve(read: () -> Int, write: (Int) -> Boolean): Int? {
        val previous = read()
        if (previous in 0..99) return previous
        val chosen = kotlin.random.Random.nextInt(100)
        return chosen.takeIf { write(it) }
    }
}

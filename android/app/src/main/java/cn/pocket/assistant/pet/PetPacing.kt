package cn.pocket.assistant.pet

data class PetPacing(val activity: Float = .5f, val actionSeconds: Float = 8f, val intervalSeconds: Float = 4f)

object PetQuietHours {
    /** Equal endpoints mean all day; overnight ranges cross midnight without special casing the date. */
    fun contains(enabled: Boolean, startHour: Int, endHour: Int, currentHour: Int): Boolean {
        if (!enabled) return false
        require(startHour in 0..23 && endHour in 0..23 && currentHour in 0..23)
        return when { startHour == endHour -> true; startHour < endHour -> currentHour in startHour until endHour; else -> currentHour >= startHour || currentHour < endHour }
    }
}

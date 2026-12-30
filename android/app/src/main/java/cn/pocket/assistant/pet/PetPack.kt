package cn.pocket.assistant.pet

import org.json.JSONObject

data class PetAnchor(val x: Float, val y: Float)
data class PetBox(val w: Float, val h: Float)
data class PetActionSpec(val file: String, val loop: Boolean = true, val speedDpS: Float = 0f)

data class PetPackManifest(
    val id: String,
    val name: String,
    val version: Int,
    val quality: String, // low, high
    val sliderOrder: Int,
    val anchor: PetAnchor,
    val box: PetBox,
    val actions: Map<String, PetActionSpec>
) {
    companion object {
        val REQUIRED_ACTIONS = setOf("idle", "walk", "happy", "sleep", "think")

        fun parse(jsonStr: String): PetPackManifest {
            val root = JSONObject(jsonStr)
            val id = root.getString("id")
            val name = root.getString("name")
            val version = root.optInt("version", 1)
            val quality = root.optString("quality", "low")
            val sliderOrder = root.optInt("slider_order", 1)

            val anchorObj = root.optJSONObject("anchor")
            val anchor = PetAnchor(
                x = anchorObj?.optDouble("x", 0.5)?.toFloat() ?: 0.5f,
                y = anchorObj?.optDouble("y", 0.8)?.toFloat() ?: 0.8f
            )

            val boxObj = root.optJSONObject("box")
            val box = PetBox(
                w = boxObj?.optDouble("w", 0.6)?.toFloat() ?: 0.6f,
                h = boxObj?.optDouble("h", 0.85)?.toFloat() ?: 0.85f
            )

            val actionsObj = root.getJSONObject("actions")
            val actions = mutableMapOf<String, PetActionSpec>()
            val keys = actionsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val aObj = actionsObj.getJSONObject(k)
                val file = aObj.getString("file")
                // Security path traversal check
                require(!file.contains("..") && !file.startsWith("/") && !file.startsWith("\\")) {
                    "Invalid action file path: $file"
                }
                actions[k] = PetActionSpec(
                    file = file,
                    loop = aObj.optBoolean("loop", true),
                    speedDpS = aObj.optDouble("speed_dp_s", 0.0).toFloat()
                )
            }

            for (req in REQUIRED_ACTIONS) {
                require(actions.containsKey(req)) {
                    "Missing required action in manifest: $req"
                }
            }

            return PetPackManifest(id, name, version, quality, sliderOrder, anchor, box, actions)
        }
    }
}

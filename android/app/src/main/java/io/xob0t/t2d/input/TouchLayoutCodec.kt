package io.xob0t.t2d.input

import org.json.JSONException
import org.json.JSONObject

/**
 * JSON (de)serialisation of a touch layout. Decoding is defensive on purpose: the file lives in
 * SharedPreferences and may come from an older app version or a hand edit. Anything unexpected is
 * dropped per field (a bad control is skipped, a bad enum falls back) and anything unparseable as a
 * whole returns null so the caller can fall back to the default layout instead of crashing.
 */
object TouchLayoutCodec {
    const val VERSION = 1

    fun toJson(layout: TouchLayout): String {
        val root = JSONObject()
        root.put("version", VERSION)
        root.put("name", layout.name)
        val arr = org.json.JSONArray()
        for (c in layout.controls) {
            val o = JSONObject()
            o.put("id", c.id)
            o.put("type", c.type.name)
            o.put("action", c.action.name)
            o.put("label", c.label)
            o.put("cx", c.cx.toDouble())
            o.put("cy", c.cy.toDouble())
            o.put("size", c.size.toDouble())
            o.put("opacity", c.opacity.toDouble())
            o.put("sensitivity", c.sensitivity.toDouble())
            o.put("deadZone", c.deadZone.toDouble())
            arr.put(o)
        }
        root.put("controls", arr)
        return root.toString()
    }

    fun fromJson(json: String?): TouchLayout? {
        if (json.isNullOrBlank()) return null
        return try {
            val root = JSONObject(json)
            if (root.optInt("version", -1) != VERSION) return null
            val arr = root.optJSONArray("controls") ?: return null
            val controls = mutableListOf<TouchControl>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id", "c$i")
                if (controls.any { it.id == id }) continue
                val type = enumOrNull<ControlType>(o.optString("type")) ?: continue
                val c = TouchControl(
                    id = id,
                    type = type,
                    action = enumOrNull<Action>(o.optString("action")) ?: Action.NONE,
                    label = o.optString("label", ""),
                    cx = o.optDouble("cx", 0.5).toFloat(),
                    cy = o.optDouble("cy", 0.5).toFloat(),
                    size = o.optDouble("size", 0.16).toFloat(),
                    opacity = o.optDouble("opacity", 0.65).toFloat(),
                    sensitivity = o.optDouble("sensitivity", 1.0).toFloat(),
                    deadZone = o.optDouble("deadZone", 0.12).toFloat()
                )
                c.sanitize()
                controls.add(c)
            }
            TouchLayout(root.optString("name", "default"), controls)
        } catch (e: JSONException) {
            null
        }
    }

    private inline fun <reified T : Enum<T>> enumOrNull(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }
}

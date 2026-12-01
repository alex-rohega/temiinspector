package hn.unitec.temiinspector

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Calibrated 2D pose (x, y in meters; theta in radians) for a saved waypoint
 * in the laboratory reference frame, used when Temi PRO SDK telemetry is unavailable.
 */
data class WaypointPose(
    val name: String,
    val x: Float,
    val y: Float,
    val thetaRad: Float
)

enum class AppMode {
    PATROL,
    PHOTO,
    VIDEO
}

enum class PatrolAction {
    PHOTOS_PER_WP,
    VIDEO_DURING_PATROL,
    NAVIGATE_ONLY
}

data class PatrolRoute(
    val name: String,
    val waypoints: List<String>
)

class WaypointStore(context: Context) {

    companion object {
        private const val PREFS_NAME = "temi_inspector_prefs"
        private const val KEY_WAYPOINTS = "waypoints_json"
        private const val KEY_CONTINUOUS_INTERVAL_MS = "continuous_interval_ms"
        private const val KEY_ACTIVE_ROUTE = "active_route_json"
        private const val KEY_SAVED_ROUTES = "saved_routes_json"
        private const val KEY_STORAGE_TREE_URI = "storage_tree_uri"
        private const val KEY_STORAGE_CUSTOM_PATH = "storage_custom_path"

        const val DEFAULT_CONTINUOUS_INTERVAL_MS = 500L

        val DEFAULT_WAYPOINTS = listOf(
            WaypointPose("wp1", 0.0f, 0.0f, 0.0f),
            WaypointPose("wp2", 1.0f, 0.0f, 0.0f),
            WaypointPose("wp3", 2.0f, 0.0f, 0.0f),
            WaypointPose("wp4", 3.0f, 0.0f, 0.0f),
            WaypointPose("wp5", 4.0f, 0.0f, 0.0f),
            WaypointPose("wp6", 5.0f, 0.0f, 0.0f)
        )
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Synchronized
    fun loadWaypoints(): MutableList<WaypointPose> {
        val raw = prefs.getString(KEY_WAYPOINTS, null) ?: return DEFAULT_WAYPOINTS.toMutableList()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<WaypointPose>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    WaypointPose(
                        name = obj.getString("name"),
                        x = obj.optDouble("x", 0.0).toFloat(),
                        y = obj.optDouble("y", 0.0).toFloat(),
                        thetaRad = obj.optDouble("thetaRad", 0.0).toFloat()
                    )
                )
            }
            if (list.isEmpty()) DEFAULT_WAYPOINTS.toMutableList() else list
        } catch (_: Exception) {
            DEFAULT_WAYPOINTS.toMutableList()
        }
    }

    @Synchronized
    fun saveWaypoints(waypoints: List<WaypointPose>) {
        val arr = JSONArray()
        for (wp in waypoints) {
            arr.put(
                JSONObject().apply {
                    put("name", wp.name)
                    put("x", wp.x.toDouble())
                    put("y", wp.y.toDouble())
                    put("thetaRad", wp.thetaRad.toDouble())
                }
            )
        }
        prefs.edit().putString(KEY_WAYPOINTS, arr.toString()).apply()
    }

    @Synchronized
    fun loadActiveRoute(): MutableList<String> {
        val raw = prefs.getString(KEY_ACTIVE_ROUTE, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val wp = arr.optString(i).trim()
                if (wp.isNotEmpty()) list.add(wp)
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveActiveRoute(route: List<String>) {
        val arr = JSONArray()
        for (wp in route) {
            arr.put(wp)
        }
        prefs.edit().putString(KEY_ACTIVE_ROUTE, arr.toString()).apply()
    }

    @Synchronized
    fun loadSavedRoutes(): MutableList<PatrolRoute> {
        val raw = prefs.getString(KEY_SAVED_ROUTES, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val routes = mutableListOf<PatrolRoute>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val name = obj.optString("name").trim()
                val wpArr = obj.optJSONArray("waypoints") ?: JSONArray()
                val wps = mutableListOf<String>()
                for (j in 0 until wpArr.length()) {
                    val wp = wpArr.optString(j).trim()
                    if (wp.isNotEmpty()) wps.add(wp)
                }
                if (name.isNotEmpty() && wps.isNotEmpty()) {
                    routes.add(PatrolRoute(name, wps))
                }
            }
            routes
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    @Synchronized
    fun saveSavedRoutes(routes: List<PatrolRoute>) {
        val arr = JSONArray()
        for (route in routes) {
            val wpArr = JSONArray()
            route.waypoints.forEach { wpArr.put(it) }
            arr.put(
                JSONObject().apply {
                    put("name", route.name)
                    put("waypoints", wpArr)
                }
            )
        }
        prefs.edit().putString(KEY_SAVED_ROUTES, arr.toString()).apply()
    }

    fun loadStorageTreeUri(): String? = prefs.getString(KEY_STORAGE_TREE_URI, null)

    fun saveStorageTreeUri(uri: String?) {
        val editor = prefs.edit()
        if (uri.isNullOrBlank()) editor.remove(KEY_STORAGE_TREE_URI)
        else editor.putString(KEY_STORAGE_TREE_URI, uri)
        editor.apply()
    }

    fun loadStorageCustomPath(): String? = prefs.getString(KEY_STORAGE_CUSTOM_PATH, null)

    fun saveStorageCustomPath(path: String?) {
        val editor = prefs.edit()
        if (path.isNullOrBlank()) editor.remove(KEY_STORAGE_CUSTOM_PATH)
        else editor.putString(KEY_STORAGE_CUSTOM_PATH, path)
        editor.apply()
    }

    fun loadContinuousIntervalMs(): Long =
        prefs.getLong(KEY_CONTINUOUS_INTERVAL_MS, DEFAULT_CONTINUOUS_INTERVAL_MS)
            .coerceIn(150L, 5000L)

    fun saveContinuousIntervalMs(intervalMs: Long) {
        prefs.edit().putLong(KEY_CONTINUOUS_INTERVAL_MS, intervalMs.coerceIn(150L, 5000L)).apply()
    }
}

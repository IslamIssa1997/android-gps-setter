package io.github.jqssun.gpssetter.utils

import io.github.jqssun.gpssetter.BuildConfig
import io.github.jqssun.gpssetter.ui.SearchResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import io.github.jqssun.gpssetter.gsApp
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import timber.log.Timber
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Place / POI search from two sources, biased to the area the map is currently showing:
 * Google Places (priority, when a key is set) and OpenStreetMap (Nominatim, free). Results are
 * returned Google-first so the more accurate matches lead. Does not change the map.
 */
object PlacesService {

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .build()

    /**
     * Runs every available source at once (OpenStreetMap always, Google when a key is set) and
     * merges the results, dropping near-duplicates. @param bounds [swLat, swLon, neLat, neLon].
     */
    suspend fun searchAll(query: String, bounds: DoubleArray?): List<SearchResult> =
        withContext(Dispatchers.IO) {
            val google = async { googlePlaces(query, bounds) }
            val osm = async { nominatim(query, bounds) }
            // Google leads (priority); OpenStreetMap follows. Near-duplicates are dropped by the
            // caller, which keeps the first occurrence -- i.e. the Google one.
            google.await() + osm.await()
        }


    private suspend fun nominatim(query: String, bounds: DoubleArray?): List<SearchResult> =
        withContext(Dispatchers.IO) {
            val q = URLEncoder.encode(query, "UTF-8")
            // bounded=1 keeps Nominatim results strictly inside the current view.
            val viewbox = bounds?.let {
                "&viewbox=${it[1]},${it[0]},${it[3]},${it[2]}&bounded=1"
            } ?: ""
            val url = "https://nominatim.openstreetmap.org/search" +
                "?q=$q&format=json&limit=10&accept-language=ar,en$viewbox"
            try {
                val request = Request.Builder()
                    .url(url)
                    .header("User-Agent", "GPSSetter/${BuildConfig.TAG_NAME} (personal use)")
                    .build()
                client.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) return@withContext emptyList()
                    val body = response.body?.string() ?: return@withContext emptyList()
                    val arr = org.json.JSONArray(body)
                    (0 until arr.length()).mapNotNull { i ->
                        val o = arr.optJSONObject(i) ?: return@mapNotNull null
                        val lat = o.optString("lat").toDoubleOrNull() ?: return@mapNotNull null
                        val lon = o.optString("lon").toDoubleOrNull() ?: return@mapNotNull null
                        SearchResult(lat, lon, o.optString("display_name", "$lat, $lon"))
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "Nominatim search error")
                emptyList()
            }
        }

    /**
     * Google search through Places API (New), Text Search.
     *
     * The older `maps/api/place/textsearch` service only accepts keys with no app lock, so its key
     * worked for anyone who copied it out of the APK. The new service honours the "Android apps"
     * key restriction as long as each request names the app and its signing-certificate SHA-1 in
     * the X-Android-Package / X-Android-Cert headers, which is what lets the key be locked to this
     * app in Google Cloud.
     */
    private suspend fun googlePlaces(query: String, bounds: DoubleArray?): List<SearchResult> =
        withContext(Dispatchers.IO) {
            val key = BuildConfig.PLACES_API_KEY
            if (key.isBlank()) {
                Timber.i("Google Places skipped: no key")
                return@withContext emptyList()
            }
            val body = JSONObject()
                .put("textQuery", query)
                .put("languageCode", "ar")
            bounds?.let {
                // Prefer results around the area the map is showing (50 km is the API's maximum).
                body.put(
                    "locationBias", JSONObject().put(
                        "circle", JSONObject()
                            .put(
                                "center", JSONObject()
                                    .put("latitude", (it[0] + it[2]) / 2)
                                    .put("longitude", (it[1] + it[3]) / 2)
                            )
                            .put("radius", 50000.0)
                    )
                )
            }
            val request = Request.Builder()
                .url("https://places.googleapis.com/v1/places:searchText")
                .header("X-Goog-Api-Key", key)
                // Only the fields we show. The field mask also decides the billing tier.
                .header("X-Goog-FieldMask", "places.displayName,places.formattedAddress,places.location")
                .apply {
                    appIdentity?.let { (pkg, sha1) ->
                        header("X-Android-Package", pkg)
                        header("X-Android-Cert", sha1)
                    }
                }
                .post(body.toString().toRequestBody("application/json".toMediaType()))
                .build()
            try {
                client.newCall(request).execute().use { response ->
                    val text = response.body?.string() ?: return@withContext emptyList()
                    if (!response.isSuccessful) {
                        val err = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
                        Timber.w(
                            "Google Places refused: %d %s (%s)", response.code,
                            err?.optString("status"), err?.optString("message")
                        )
                        return@withContext emptyList()
                    }
                    val places = JSONObject(text).optJSONArray("places")
                        ?: return@withContext emptyList()
                    (0 until places.length()).mapNotNull { i ->
                        val o = places.optJSONObject(i) ?: return@mapNotNull null
                        val loc = o.optJSONObject("location") ?: return@mapNotNull null
                        val lat = loc.optDouble("latitude", Double.NaN)
                        val lon = loc.optDouble("longitude", Double.NaN)
                        if (lat.isNaN() || lon.isNaN()) return@mapNotNull null
                        val name = o.optJSONObject("displayName")?.optString("text").orEmpty()
                        val addr = o.optString("formattedAddress")
                        val label = when {
                            name.isBlank() -> addr.ifBlank { "$lat, $lon" }
                            addr.isNotBlank() -> "$name — $addr"
                            else -> name
                        }
                        SearchResult(lat, lon, label)
                    }
                }
            } catch (e: Exception) {
                Timber.w(e, "Google Places search error")
                emptyList()
            }
        }

    /**
     * This app's package name and the SHA-1 of its signing certificate (upper-case hex, no colons),
     * the pair Google checks against an "Android apps" key restriction. Read from the installed
     * package itself, so it is always the key the running APK was actually signed with.
     */
    private val appIdentity: Pair<String, String>? by lazy {
        runCatching {
            val pm = gsApp.packageManager
            val pkg = gsApp.packageName
            val certs: Array<Signature> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES)
                    .signingInfo?.apkContentsSigners ?: emptyArray()
            } else {
                @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures ?: emptyArray()
            }
            val cert = certs.firstOrNull() ?: return@runCatching null
            val sha1 = MessageDigest.getInstance("SHA-1").digest(cert.toByteArray())
                .joinToString("") { "%02X".format(it) }
            pkg to sha1
        }.onFailure { Timber.w(it, "could not read app signature for Places") }.getOrNull()
    }
}

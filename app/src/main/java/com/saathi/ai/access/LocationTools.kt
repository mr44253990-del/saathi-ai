package com.saathi.ai.access

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Looper
import androidx.core.content.ContextCompat
import com.google.android.gms.location.LocationCallback
import com.google.android.gms.location.LocationRequest
import com.google.android.gms.location.LocationResult
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Tasks
import com.saathi.ai.data.MemoryStore
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Location + maps (Wave-4).
 *
 * গোপনীয়তা — এটাই প্রথম নিয়ম:
 *  • লোকেশন নেওয়া হয় শুধু ব্যবহারকারী চাইলে (এই ফাংশনগুলো ডাকলেই), কখনো
 *    ব্যাকগ্রাউন্ডে বা নিজে থেকে নয়; কোথাও আপলোড হয় না, কোনো সার্ভারে যায় না।
 *  • সেভ করা জায়গা থাকে শুধু ফোনে, MemoryStore-এ (kind="location") — ব্যবহারকারী
 *    `memory_forget` দিয়ে যেকোনো সময় মুছে ফেলতে পারে।
 *  • অনুমতি না থাকলে বাংলায় কারণ + সেটিংসের পথ জানানো হয়, জোর করা হয় না।
 *
 * বাস্তবায়নের অবস্থা: এই ক্লাসটি সম্পূর্ণ — FusedLocation, Geocoder, সেভ করা
 * জায়গা, নেভিগেশন intent সবই এখানে। Live টুল থেকে ডাকার ওয়্যারিং
 * (ToolExecutor-এর when-শাখা) Wave-5-এর কাজ; Registry-তে টুল তিনটি ঘোষণা
 * করা হয়েছে মাত্র।
 *
 * সতর্কতা: [getCurrentLocation] ভেতরে [Tasks.await] ব্যবহার করে — মেইন
 * থ্রেডে ডেকো না; ToolExecutor-এর মতো ব্যাকগ্রাউন্ড থ্রেড থেকে ডাকো।
 */
class LocationTools(private val context: Context) {

    data class CurrentLocation(
        val latitude: Double,
        val longitude: Double,
        val address: String,
        val fresh: Boolean
    )

    data class SavedPlace(
        val name: String,
        val latitude: Double,
        val longitude: Double,
        val address: String,
        val savedAt: Long
    )

    companion object {
        /** One-shot location fix waits at most this long. */
        const val LOCATION_TIMEOUT_MS = 10_000L
    }

    fun hasPermission(): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED

    /** Bangla message for "permission missing", with the exact path to grant it. */
    fun permissionMissingMessage(): String = buildString {
        appendLine("লোকেশন অনুমতি দেওয়া নেই, তাই বর্তমান অবস্থান বলতে পারছি না।")
        appendLine("কেন দরকার: তুমি চাইলে তোমার অবস্থান, ঠিকানা বা নেভিগেশন দিতে।")
        appendLine("কীভাবে দেবে: সেটিংস → অ্যাপ → Jimi → Permissions → Location → অ্যাপ ব্যবহারের সময় অনুমতি দাও")
        append("অনুমতি দিলে আবার বলো — লোকেশন শুধু তুমি চাইলেই নেওয়া হবে, কোথাও পাঠানো হবে না।")
    }

    private fun providersOn(): Boolean = try {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    } catch (_: Throwable) {
        false
    }

    /** Current GPS/network location + address, as a Bangla report. */
    fun getCurrentLocation(): String {
        if (!hasPermission()) return permissionMissingMessage()
        if (!providersOn()) {
            return "লোকেশন চালু নেই — ফোনের লোকেশন (GPS) চালু করে আবার বলো। " +
                "সেটিংস খুলতে চাইলে বলো «লোকেশন সেটিংস খোলো»।"
        }
        val loc = try {
            lastKnownOrFresh()
        } catch (t: SecurityException) {
            return permissionMissingMessage()
        } catch (t: Throwable) {
            return "লোকেশন নেওয়া গেল না (${t.message}) — GPS সিগন্যাল দুর্বল হতে পারে, খোলা জায়গায় গিয়ে আবার চেষ্টা করো।"
        } ?: return "এখনো লোকেশন পাওয়া যায়নি — GPS সিগন্যাল খুঁজছে, কয়েক সেকেন্ড পরে আবার বলো।"
        val address = reverseGeocode(loc.latitude, loc.longitude)
        val freshNote = if (loc.fresh) "এইমাত্র নেওয়া" else "শেষ জানা (কিছুটা পুরনো হতে পারে)"
        return buildString {
            appendLine("তোমার বর্তমান অবস্থান ($freshNote):")
            appendLine("• ঠিকানা: $address")
            appendLine("• অক্ষাংশ: ${loc.latitude} · দ্রাঘিমাংশ: ${loc.longitude}")
            append("ম্যাপে দেখতে চাইলে বলো «ম্যাপে দেখাও», নেভিগেশন চাইলে বলো «এখানে নেভিগেট করো»।")
        }
    }

    /** Data version of the current location (null when unavailable). */
    fun currentLocationData(): CurrentLocation? {
        if (!hasPermission() || !providersOn()) return null
        return runCatching { lastKnownOrFresh() }.getOrNull()
    }

    private fun lastKnownOrFresh(): CurrentLocation? {
        val client = LocationServices.getFusedLocationProviderClient(context)
        // 1) Cheapest first: the last known fix.
        val last = runCatching {
            Tasks.await(client.lastLocation, LOCATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrNull()
        if (last != null) {
            return CurrentLocation(
                last.latitude, last.longitude,
                reverseGeocode(last.latitude, last.longitude), fresh = false
            )
        }
        // 2) No cached fix — ask once, with a timeout, then stop.
        var fresh: Location? = null
        val latch = CountDownLatch(1)
        val request = LocationRequest.Builder(Priority.PRIORITY_HIGH_ACCURACY, 5_000L)
            .setMaxUpdates(1)
            .setDurationMillis(LOCATION_TIMEOUT_MS)
            .build()
        val callback = object : LocationCallback() {
            override fun onLocationResult(result: LocationResult) {
                fresh = result.lastLocation
                latch.countDown()
            }
        }
        runCatching {
            client.requestLocationUpdates(request, callback, Looper.getMainLooper())
            latch.await(LOCATION_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }
        runCatching { client.removeLocationUpdates(callback) }
        val got = fresh ?: return null
        return CurrentLocation(
            got.latitude, got.longitude,
            reverseGeocode(got.latitude, got.longitude), fresh = true
        )
    }

    @Suppress("DEPRECATION")
    private fun reverseGeocode(lat: Double, lng: Double): String {
        val fallback = "অক্ষাংশ $lat, দ্রাঘিমাংশ $lng"
        return runCatching {
            val geocoder = Geocoder(context, Locale("bn", "BD"))
            val list = geocoder.getFromLocation(lat, lng, 1) ?: return fallback
            val a = list.firstOrNull() ?: return fallback
            a.getAddressLine(0)
                ?: listOfNotNull(a.locality, a.subAdminArea, a.adminArea, a.countryName)
                    .filter { it.isNotBlank() }.joinToString(", ").ifBlank { fallback }
        }.getOrDefault(fallback)
    }

    // ------------------------------------------------------------ saved places

    /** Saves a named place in MemoryStore (kind="location", on-device only). */
    fun saveLocation(name: String, lat: Double, lng: Double, address: String = ""): String {
        val clean = name.trim()
        if (clean.isBlank()) return "ব্যর্থ: জায়গাটার নাম দাও — যেমন «বাসা» বা «অফিস»"
        if (lat !in -90.0..90.0 || lng !in -180.0..180.0) {
            return "ব্যর্থ: অক্ষাংশ -৯০..৯০ ও দ্রাঘিমাংশ -১৮০..১৮০-এর মধ্যে হতে হবে"
        }
        val addr = address.trim().ifBlank { reverseGeocode(lat, lng) }
        MemoryStore(context).remember(
            key = "লোকেশন: $clean",
            value = "$lat,$lng | $addr",
            kind = "location"
        )
        return "সফল: «$clean» সেভ হয়েছে — $addr ($lat, $lng)। " +
            "মুছতে চাইলে বলো «মেমোরি থেকে লোকেশন মুছে দাও»।"
    }

    /** Saves the *current* location under a name (asks for a fix first). */
    fun saveCurrentLocation(name: String): String {
        if (!hasPermission()) return permissionMissingMessage()
        val cur = currentLocationData()
            ?: return "বর্তমান লোকেশন পাওয়া যায়নি — GPS চালু করে খোলা জায়গায় গিয়ে আবার চেষ্টা করো।"
        return saveLocation(name, cur.latitude, cur.longitude, cur.address)
    }

    fun findSavedLocation(name: String): SavedPlace? {
        val q = name.trim().lowercase()
        if (q.isBlank()) return null
        val entry = MemoryStore(context).locations().firstOrNull { e ->
            val n = e.key.removePrefix("লোকেশন:").trim().lowercase()
            n == q || n.contains(q) || q.contains(n)
        } ?: return null
        val parts = entry.value.split("|")
        val coords = parts.getOrNull(0)?.trim()?.split(",") ?: return null
        val lat = coords.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return null
        val lng = coords.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return null
        return SavedPlace(
            name = entry.key.removePrefix("লোকেশন:").trim(),
            latitude = lat, longitude = lng,
            address = parts.getOrNull(1)?.trim().orEmpty(),
            savedAt = entry.createdAt
        )
    }

    /** Bangla report for one saved place (or "not found"). */
    fun getSavedLocation(name: String): String {
        val place = findSavedLocation(name)
            ?: return "«$name» নামে কোনো সেভ করা জায়গা নেই। " +
                "সেভ করতে বলো «এই জায়গাটা বাসা নামে সেভ করো»।"
        return buildString {
            appendLine("সেভ করা জায়গা — ${place.name}:")
            if (place.address.isNotBlank()) appendLine("• ঠিকানা: ${place.address}")
            appendLine("• অক্ষাংশ: ${place.latitude} · দ্রাঘিমাংশ: ${place.longitude}")
            append("নেভিগেশন চাইলে বলো «${place.name}-এ নেভিগেট করো»।")
        }
    }

    fun listSavedLocations(): String {
        val places = MemoryStore(context).locations()
        if (places.isEmpty()) return "কোনো জায়গা সেভ করা নেই — «এই জায়গাটা বাসা নামে সেভ করো» বললে সেভ হবে।"
        return buildString {
            appendLine("সেভ করা জায়গা (${places.size}টি):")
            places.forEach { e ->
                appendLine("• ${e.key.removePrefix("লোকেশন:").trim()} — ${e.value.take(90)}")
            }
        }
    }

    // ------------------------------------------------------------- navigation

    /**
     * Opens Google Maps navigation: a saved place name, "lat,lng", or any
     * place/address text. Falls back to a Maps directions web link when the
     * `google.navigation:` intent has no handler.
     */
    fun navigateTo(query: String): String {
        val q = query.trim()
        if (q.isBlank()) return "ব্যর্থ: কোথায় নেভিগেট করব তা বলো — জায়গার নাম বা ঠিকানা।"
        val saved = findSavedLocation(q)
        val uri = when {
            saved != null -> Uri.parse("google.navigation:q=${saved.latitude},${saved.longitude}")
            q.matches(Regex("-?\\d+(\\.\\d+)?\\s*,\\s*-?\\d+(\\.\\d+)?")) ->
                Uri.parse("google.navigation:q=${q.replace(" ", "")}")
            else -> Uri.parse("google.navigation:q=${Uri.encode(q)}")
        }
        val label = saved?.name ?: q
        return try {
            val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = context.packageManager.resolveActivity(
                intent, PackageManager.MATCH_DEFAULT_ONLY
            )
            if (resolved != null) {
                context.startActivity(intent)
                "নেভিগেশন খুলে দিয়েছি — গন্তব্য: $label। রাস্তায় সাবধানে যেও।"
            } else {
                // No Maps app: open directions in the browser instead.
                val web = Intent(
                    Intent.ACTION_VIEW,
                    Uri.parse(
                        "https://www.google.com/maps/dir/?api=1&destination=" + Uri.encode(label)
                    )
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(web)
                "ম্যাপ অ্যাপ নেই, তাই ব্রাউজারে দিকনির্দেশনা খুলে দিয়েছি — গন্তব্য: $label।"
            }
        } catch (t: Throwable) {
            "নেভিগেশন খোলা গেল না (${t.message}) — গন্তব্য ছিল: $label।"
        }
    }
}

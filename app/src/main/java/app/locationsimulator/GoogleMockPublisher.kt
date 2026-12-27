package app.locationsimulator

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.SystemClock
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailabilityLight
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import java.util.concurrent.Executor

/** Use the public mock feed for clients of Google Play services' fused location API. */
internal class GoogleMockPublisher private constructor(
    private val client: FusedLocationProviderClient, handler: Handler
) {
    private val callbacks = Executor { handler.post(it) }
    private var requested = false
    private var enabled = false
    private var pending = false
    private var closed = false
    private var retryAt = 0L
    private var deliveredAt = 0L
    private var readingAt = 0L
    var lastReading: Location? = null
        private set

    fun recentlyDelivered(now: Long): Boolean = deliveredAt > 0 && now - deliveredAt < 4000

    fun publish(location: Location) {
        if (closed || pending || SystemClock.elapsedRealtime() < retryAt) return
        pending = true
        try {
            if (!enabled) {
                requested = true
                client.setMockMode(true).addOnCompleteListener(callbacks) { result ->
                    pending = false
                    if (!closed) {
                        if (result.isSuccessful) {
                            enabled = true
                            if (SystemClock.elapsedRealtime() - location.elapsedRealtimeNanos / 1_000_000 < 2000) {
                                publish(location)
                            }
                        } else retry()
                    }
                }
            } else {
                client.setMockLocation(location).addOnCompleteListener(callbacks) { result ->
                    pending = false
                    if (!closed) {
                        if (result.isSuccessful) {
                            deliveredAt = location.elapsedRealtimeNanos / 1_000_000
                            checkReadback()
                        } else retry()
                    }
                }
            }
        } catch (_: RuntimeException) {
            retry()
        }
    }

    private fun retry() {
        enabled = false
        pending = false
        deliveredAt = 0L
        retryAt = SystemClock.elapsedRealtime() + 4000
    }

    private fun checkReadback() {
        val now = SystemClock.elapsedRealtime()
        if (now - readingAt < 3000) return
        readingAt = now
        runCatching {
            client.lastLocation.addOnCompleteListener(callbacks) { result ->
                if (!closed && readingAt == now) {
                    lastReading = if (result.isSuccessful) result.result else null
                    val observed = lastReading
                    if (observed != null && observed.elapsedRealtimeNanos / 1_000_000 > deliveredAt && !observed.isSimulated()) {
                        enabled = false
                    }
                }
            }
        }
    }

    fun close() {
        closed = true
        if (requested) runCatching { client.setMockMode(false) }
    }

    companion object {
        fun open(context: Context, handler: Handler): GoogleMockPublisher? = runCatching {
            val availability = GoogleApiAvailabilityLight.getInstance().isGooglePlayServicesAvailable(context)
            if (availability == ConnectionResult.SUCCESS) {
                GoogleMockPublisher(LocationServices.getFusedLocationProviderClient(context.applicationContext), handler)
            } else null
        }.getOrNull()
    }
}

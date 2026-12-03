package com.looseleaf.app.utils

import android.Manifest
import android.app.Application
import android.content.Context
import android.location.LocationManager
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LocationHelperTest {

    @Test
    fun `returns null safely when location permission is missing`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).denyPermissions(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )

        assertFalse(LocationHelper.hasLocationPermission(app))
        val resolved = withContext(Dispatchers.IO) {
            LocationHelper.getCurrentLocation(app)
        }
        assertNull(resolved)
    }

    @Test
    fun `getCurrentLocation on Dispatchers IO dispatches to main thread safely without Looper prepare exception`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION)
        assertTrue(LocationHelper.hasLocationPermission(app))

        val locationManager = app.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        shadowOf(locationManager).setProviderEnabled(LocationManager.GPS_PROVIDER, true)

        // Dispatch from Dispatchers.IO without a fresh lastKnownLocation so single-update callback registration
        // runs cleanly via ContextCompat.getMainExecutor(context) / Looper.getMainLooper() without Looper.prepare() error.
        val resolved = withContext(Dispatchers.IO) {
            withTimeoutOrNull(250L) {
                LocationHelper.getCurrentLocation(app)
            }
        }
        assertNull(resolved)
    }
}

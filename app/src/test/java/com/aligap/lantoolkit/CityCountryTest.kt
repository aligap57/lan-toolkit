package com.aligap.lantoolkit

import com.aligap.lantoolkit.net.NetInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CityCountryTest {
    @Test fun both() = assertEquals("Tehran, Iran", NetInfo.cityCountry("Tehran", "Iran"))
    @Test fun onlyCountry() = assertEquals("Iran", NetInfo.cityCountry("", "Iran"))
    @Test fun onlyCity() = assertEquals("Tehran", NetInfo.cityCountry(" Tehran ", null))
    @Test fun none() = assertNull(NetInfo.cityCountry(" ", ""))
}

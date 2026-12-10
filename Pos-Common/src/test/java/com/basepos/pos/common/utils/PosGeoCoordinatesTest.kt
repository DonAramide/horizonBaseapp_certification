package com.basepos.pos.common.utils

import org.junit.Assert.assertEquals
import org.junit.Test

class PosGeoCoordinatesTest {
    @Test
    fun field120_matchesNusSample_lagos() {
        assertEquals(
            "010806.524400209003.37921",
            PosGeoCoordinates.toField120(6.52440, 3.37921),
        )
    }

    @Test
    fun field120_padsLatitudeAndLongitudeDegrees() {
        assertEquals("06.50000", PosGeoCoordinates.formatLatitude(6.5))
        assertEquals("003.37921", PosGeoCoordinates.formatLongitude(3.37921))
    }

    @Test
    fun field120_usesSignedValuesForSouthAndWest() {
        assertEquals(
            "0109-06.524400210-003.37921",
            PosGeoCoordinates.toField120(-6.52440, -3.37921),
        )
    }
}

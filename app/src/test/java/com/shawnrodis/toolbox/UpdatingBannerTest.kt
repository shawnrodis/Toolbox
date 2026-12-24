package com.shawnrodis.toolbox

import com.shawnrodis.toolbox.data.updatingBannerText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdatingBannerTest {
    @Test fun bannerShowsWhileUpdating() {
        assertEquals("Updating to v1.3.22 — downloading 42%",
            updatingBannerText(true, "1.3.22", 42, null))
        assertEquals("waiting", updatingBannerText(false, "1.3.22", -1, "waiting"))
        assertNull(updatingBannerText(false, "1.3.22", -1, null))
    }
}

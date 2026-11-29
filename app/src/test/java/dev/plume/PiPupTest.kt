package dev.plume

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PiPupTest {
    @Test fun routes() {
        assertEquals(PiPupRoute.NOTIFY, pipupRoute("POST", "/notify"))
        assertEquals(PiPupRoute.CANCEL, pipupRoute("POST", "/cancel"))
        assertEquals(PiPupRoute.STATUS, pipupRoute("GET", "/"))
        assertEquals(PiPupRoute.NOT_FOUND, pipupRoute("PUT", "/notify"))
        assertEquals(PiPupRoute.NOT_FOUND, pipupRoute("POST", "/other"))
    }

    @Test fun nothingToShow() {
        assertNull(pipupNote("", "  ", 5, null))
        assertNull(pipupNote(null, null, 5, null))
    }

    @Test fun messageOnlyBecomesTitle() {
        val n = pipupNote("", "Front door", 5, null)!!
        assertEquals("Front door", n.title)
        assertNull(n.message)
    }

    @Test fun durationDefaultAndLimits() {
        assertEquals(30, pipupNote("a", null, 0, null)!!.seconds)
        assertEquals(3, pipupNote("a", null, 1, null)!!.seconds)
        assertEquals(600, pipupNote("a", null, 99_999, null)!!.seconds)
        assertEquals(12, pipupNote("a", null, 12, null)!!.seconds)
    }

    @Test fun onlyWebPictures() {
        assertEquals("http://cam/snap.jpg", pipupNote("a", "b", 5, " http://cam/snap.jpg ")!!.image)
        assertNull(pipupNote("a", "b", 5, "file:///sdcard/x.jpg")!!.image)
    }
}

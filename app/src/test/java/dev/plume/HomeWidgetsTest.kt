package dev.plume

import org.junit.Assert.assertEquals
import org.junit.Test

class HomeWidgetsTest {
    @Test fun roundTrip() {
        val list = listOf(HomeWidget(12, 60, WidgetSize.MEDIUM), HomeWidget(15, 0, WidgetSize.LARGE))
        assertEquals("12:60:m,15:0:l", formatWidgets(list))
        assertEquals(list, parseWidgets("12:60:m,15:0:l"))
    }

    @Test fun brokenEntriesDropped() {
        assertEquals(emptyList<HomeWidget>(), parseWidgets(null))
        assertEquals(emptyList<HomeWidget>(), parseWidgets(""))
        assertEquals(listOf(HomeWidget(3)), parseWidgets("x:1:m,3,0:5:s,-2"))
    }

    @Test fun repeatsAndLimits() {
        assertEquals(listOf(HomeWidget(1, 100, WidgetSize.SMALL)), parseWidgets("1:250:s,1:20:l"))
        assertEquals(WIDGET_MAX, parseWidgets("1,2,3,4,5,6").size)
    }

    @Test fun move() {
        val list = listOf(HomeWidget(1), HomeWidget(2), HomeWidget(3))
        assertEquals(listOf(2, 1, 3), moveWidget(list, 2, -1).map { it.id })
        assertEquals(listOf(1, 3, 2), moveWidget(list, 2, 1).map { it.id })
        assertEquals(list, moveWidget(list, 1, -1))
        assertEquals(list, moveWidget(list, 3, 1))
        assertEquals(list, moveWidget(list, 9, 1))
    }

    @Test fun width() {
        assertEquals(132, widgetWidth(40, 80, 132)) // taller than wide: a square
        assertEquals(264, widgetWidth(160, 80, 132)) // its own 2:1
        assertEquals(343, widgetWidth(400, 40, 132)) // very wide: 2.6 ×
        assertEquals(264, widgetWidth(0, 0, 132)) // unknown: 2:1
    }
}

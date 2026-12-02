package cn.gridcalc.gridcalc

import org.junit.Assert.assertEquals
import org.junit.Test

/** 白银取数源：与黄金/大宗同走东财（COMEX 白银 101.SI00Y，带成交量）。 */
class SilverEastmoneySourceTest {
    @Test
    fun silverLegNamesAreEastmoney() {
        assertEquals(listOf("东财"), MktData.legNames("XAGUSD"))
        assertEquals(listOf("东财"), MktData.legNames("SI=F"))
    }

    @Test
    fun silverSecidIsComexSilver() {
        assertEquals("101.SI00Y", MktData.emSecid("SI=F"))
        assertEquals("101.SI00Y", MktData.emSecid("XAGUSD"))
    }
}
